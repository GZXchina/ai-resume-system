package cn.course.airesume.resume;

import org.springframework.stereotype.Component;

/**
 * 简历文本视图：把结构化简历拼成用于关键词比对的纯文本。
 * 分析任务（RuleEngine/AiClient）与岗位匹配度排序共用同一口径，避免两处结果不一致。
 */
@Component // 统一口径的文本构建器，被分析与岗位匹配共同复用
public class ResumeTextService {
    private final ResumeDao resumeDao; // 需要读简历主体、技能与项目

    // 注入简历访问层
    public ResumeTextService(ResumeDao resumeDao) {
        this.resumeDao = resumeDao; // 保存引用
    }

    // 拼接简历纯文本：自我评价 + 技能列表 + 各项目的标题与描述
    public String build(long resumeId) {
        return resumeDao.findById(resumeId).map(r -> { // 简历不存在时走 orElse 返回空串
            StringBuilder sb = new StringBuilder(); // 逐段累加文本
            sb.append(r.summary() == null ? "" : r.summary()).append(' '); // 自我评价，null 转空串，段间补空格避免词粘连
            resumeDao.listSkills(resumeId).forEach(s -> sb.append(s).append(' ')); // 技能逐个追加
            resumeDao.listProjects(resumeId).forEach(p ->
                    sb.append(p.title() == null ? "" : p.title()).append(' ') // 项目标题
                      .append(p.description() == null ? "" : p.description()).append(' ')); // 项目描述
            return sb.toString(); // 返回拼好的文本
        }).orElse(""); // 简历不存在返回空串，调用方按「全部关键词缺失」处理
    }
}
