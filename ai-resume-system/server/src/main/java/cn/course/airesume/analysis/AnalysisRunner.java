package cn.course.airesume.analysis;

import cn.course.airesume.job.JobDao;
import cn.course.airesume.resume.ResumeTextService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * 分析任务异步执行器（独立 Bean，保证 @Async 经代理生效）。
 * AI 模式 30 秒超时判失败（BR-ANALYSIS-03）；规则模式本地计算（BR-ANALYSIS-04）；
 * demoFail 用于课堂演示失败与重试路径。
 */
@Component // 独立注册为 Bean：@Async 必须走 Spring 代理，写在 Service 内部自调用会失效
public class AnalysisRunner {
    private static final Logger log = LoggerFactory.getLogger(AnalysisRunner.class); // 记录降级/失败等关键日志

    private final AnalysisDao analysisDao; // 分析任务表的读写：取任务、写成功/失败/降级结果
    private final ResumeTextService resumeTextService; // 把简历对象拼成用于比对的纯文本
    private final JobDao jobDao; // 岗位表：取 JD 与关键词
    private final RuleEngine ruleEngine; // 规则模式分析器（关键词交集）
    private final AiClient aiClient; // AI 模式调用器（OpenAI 兼容网关）
    private final ObjectMapper objectMapper; // 把建议列表序列化为 JSON 字符串存库
    /** 规则模式的展示延迟：仅用于课堂演示「分析中」状态，生产可设 0 关闭 */
    private final long ruleDelayMs; // 由 demo.rule-delay-ms 注入，默认 1200ms

    // 全部依赖构造器注入，ruleDelayMs 用 @Value 直接从配置读取（${键:默认值} 语法）
    public AnalysisRunner(AnalysisDao analysisDao, ResumeTextService resumeTextService, JobDao jobDao,
                          RuleEngine ruleEngine, AiClient aiClient, ObjectMapper objectMapper,
                          @Value("${demo.rule-delay-ms:1200}") long ruleDelayMs) {
        this.analysisDao = analysisDao; // 保存 DAO 引用
        this.resumeTextService = resumeTextService; // 保存简历文本服务引用
        this.jobDao = jobDao; // 保存岗位 DAO 引用
        this.ruleEngine = ruleEngine; // 保存规则引擎引用
        this.aiClient = aiClient; // 保存 AI 客户端引用
        this.objectMapper = objectMapper; // 保存 Jackson 序列化器引用
        this.ruleDelayMs = ruleDelayMs; // 保存演示延迟配置
    }

    @Async // 交给 Spring 异步线程池执行：接口先返回任务号，前端再轮询状态
    public void run(String taskId) {
        long start = System.currentTimeMillis(); // 记录开始时间，用于计算耗时（写入任务的 duration）
        AnalysisDao.TaskRow task = analysisDao.findById(taskId).orElse(null); // 重新读库拿到任务快照（状态/方式/demo 标记）
        if (task == null || !"RUNNING".equals(task.status())) return; // 任务不存在或已被置为终态：直接放弃，避免重复执行
        try {
            // 演示分支：勾选了「模拟分析超时」时不调用任何服务，直接睡 2 秒后置失败
            if (task.demoFail()) {
                Thread.sleep(2000); // 模拟真实超时的等待过程，让前端能看到「分析中」
                analysisDao.markFailed(taskId, elapsed(start), // 写入失败状态与耗时
                        "AI 服务响应超时（演示模拟），本次分析未生成结果。"); // 失败原因会展示在结果卡上
                return; // 演示分支结束，不再走后续分析逻辑
            }
            String resumeText = resumeTextService.build(task.resumeId()); // 简历侧输入：简介 + 技能 + 项目描述的拼接文本
            JobDao.JobRow job = jobDao.findById(task.jobId()) // 岗位侧输入：JD 与关键词
                    .orElseThrow(() -> new IllegalStateException("岗位不存在")); // 岗位被删则抛异常，落到下方通用 catch
            List<String> keywords = splitKeywords(job.keywords()); // 岗位已填关键词优先：逗号分隔字符串拆成列表
            if (keywords.isEmpty()) keywords = RuleEngine.extractKeywords(job.jd()); // 没填关键词时从 JD 正文用正则兜底抽取

            // 规则模式：本地计算，不依赖网络
            if ("RULE".equals(task.mode())) {
                if (ruleDelayMs > 0) Thread.sleep(ruleDelayMs); // 演示用延迟，可配置
                RuleEngine.RuleResult r = ruleEngine.compute(resumeText, keywords); // 关键词交集 + 模板建议
                analysisDao.markSuccess(taskId, r.score(), elapsed(start), // 落库：分数、耗时
                        String.join(",", r.missing()), objectMapper.writeValueAsString(r.suggestions())); // 缺失词拼逗号串，建议存 JSON
                return; // 规则模式结束
            }

            // AI 模式：调用大模型分析（超时/异常由 AiClient 抛 AiException 统一处理）
            AiClient.AiResult r = aiClient.analyze(resumeText, job.jd(), keywords, task.model()); // 传入简历、JD、关键词与所选模型
            analysisDao.markSuccess(taskId, r.score(), elapsed(start), // AI 结果同样按统一结构落库
                    String.join(",", r.missing()), objectMapper.writeValueAsString(r.suggestions()));
        } catch (AiClient.AiException e) {
            log.warn("任务 {} AI 分析失败：{}", taskId, e.getMessage()); // 记一条告警，便于课堂演示时定位
            if (e.isUnavailable() && "AI".equals(task.mode())) {
                // AI 未启动/无法连接：按 BR-ANALYSIS-04 降级规则模式，不中断流程
                fallbackToRule(task, start, e.getMessage()); // 降级后仍给出可用结果，只是标注原因
            } else {
                // 超时、HTTP 错误、返回格式异常：按 BR-ANALYSIS-03/05 置为失败，可重试
                analysisDao.markFailed(taskId, elapsed(start), e.getMessage()); // 置失败，前端展示「重试」按钮
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // 恢复中断标记，避免吞掉线程中断状态
            analysisDao.markFailed(taskId, elapsed(start), "分析任务被中断，请重试。"); // 服务关闭等场景：置失败
        } catch (Exception e) {
            log.error("任务 {} 执行异常", taskId, e); // 兜底异常（如岗位被删、JSON 序列化失败）
            analysisDao.markFailed(taskId, elapsed(start), "系统异常导致分析失败，请重试。"); // 统一文案，不向前端泄露堆栈
        }
    }

    /** AI 服务不可达时的规则降级：结果可用，但明确标注降级原因与分析方式。 */
    private void fallbackToRule(AnalysisDao.TaskRow task, long start, String cause) {
        try {
            String resumeText = resumeTextService.build(task.resumeId()); // 重新取简历文本（与主流程一致）
            JobDao.JobRow job = jobDao.findById(task.jobId()).orElse(null); // 岗位取不到也不阻断降级，允许 null
            List<String> keywords = job == null ? new ArrayList<>() : splitKeywords(job.keywords()); // 无岗位时用空关键词列表
            if (keywords.isEmpty() && job != null) keywords = RuleEngine.extractKeywords(job.jd()); // 有 JD 就兜底抽词
            RuleEngine.RuleResult r = ruleEngine.compute(resumeText, keywords); // 本地规则计算
            analysisDao.markRuleFallback(task.id(), r.score(), elapsed(start), // 写库时标记为「降级」而非普通成功
                    String.join(",", r.missing()), objectMapper.writeValueAsString(r.suggestions()),
                    "AI 服务不可用，已自动降级为规则模式（关键词覆盖率）。原因：" + cause); // 原因拼进提示，前端以 warn 横幅展示
        } catch (Exception e) {
            log.error("任务 {} 规则降级失败", task.id(), e); // 降级也失败说明数据层有问题
            analysisDao.markFailed(task.id(), elapsed(start), "AI 服务不可用且规则降级失败，请重试。"); // 只能置失败
        }
    }

    // 把岗位表里「逗号分隔的关键词字符串」拆成列表：去空格、丢空项，任一为 null 都安全
    private static List<String> splitKeywords(String keywords) {
        if (keywords == null || keywords.isBlank()) return new ArrayList<>(); // 空串/空白直接返回空列表
        return Arrays.stream(keywords.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList(); // 拆分 → 去空格 → 过滤空串
    }

    // 计算耗时（秒，保留一位小数）：毫秒差除以 100 四舍五入后再除以 10，避免浮点误差
    private static double elapsed(long start) {
        return Math.round((System.currentTimeMillis() - start) / 100.0) / 10.0; // 例：12345ms → 12.3
    }
}
