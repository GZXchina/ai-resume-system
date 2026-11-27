package cn.course.airesume.analysis;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 规则模式分析器（BR-ANALYSIS-04）：
 * 对 JD 关键词与简历技能/描述做交集与差集，输出匹配度、缺失关键词与模板化建议。
 * 不依赖任何外部服务，保证 AI 不可用时核心流程仍可完成。
 */
@Component // 交给 Spring 管理，便于被 AiClient / AnalysisRunner 直接注入
public class RuleEngine {

    // 规则模式的输出契约：score=匹配分，missing=简历里没出现的关键词，suggestions=模板化建议
    public record RuleResult(int score, List<String> missing, List<Map<String, String>> suggestions) {}

    /** resumeText：summary + skills + 项目描述拼接；keywords：JD 关键词列表。 */
    public RuleResult compute(String resumeText, List<String> keywords) {
        String text = resumeText == null ? "" : resumeText.toLowerCase(); // 空值兜底并统一转小写，实现不区分大小写比对
        List<String> hits = new ArrayList<>(); // 命中（简历中出现过）的关键词
        List<String> missing = new ArrayList<>(); // 未命中（缺失）的关键词
        for (String k : keywords) { // 逐个关键词做包含判断，本质是字符串交集
            if (k == null || k.isBlank()) continue; // 跳过空关键词，避免 contains("") 永远命中
            if (text.contains(k.trim().toLowerCase())) hits.add(k.trim()); // 命中：按原始大小写记入 hits
            else missing.add(k.trim()); // 未命中：记入 missing，后续据此生成建议
        }
        // 打分公式：基础 50 分 + 命中率 × 40 - 固定 7 分校正；无关键词时按 0.5 命中率估算，避免除零
        int score = (int) Math.round(50 + (keywords.isEmpty() ? 0.5 : (double) hits.size() / keywords.size()) * 40 - 7);
        score = Math.max(43, Math.min(91, score)); // 夹在 43~91：规则模式不给满分，也不至于过低
        return new RuleResult(score, missing, buildSuggestions(missing)); // 打包结果（建议依赖缺失词生成）
    }

    // 生成四条固定建议：先声明「这是规则模式」，再按缺失关键词、项目描述、个人信息依次补充
    private List<Map<String, String>> buildSuggestions(List<String> missing) {
        List<Map<String, String>> list = new ArrayList<>(); // 建议列表，元素为 {module, level, text}
        // 第一条固定出现：明确告知用户本次未调用大模型，降低对结果精度的预期
        list.add(suggestion("分析方式", "medium",
                "本次为规则模式：仅对 JD 关键词与简历技能/描述做交集比对，未调用大模型；结果仅供参考，服务恢复后可重新分析。"));
        if (!missing.isEmpty()) { // 只有确实缺失关键词才追加这条，避免无意义建议
            // 取前 3 个缺失词拼进文案（subList 上界用 min 防止越界），让建议具体可操作
            list.add(suggestion("技能清单", "high",
                    "JD 中的「" + String.join("、", missing.subList(0, Math.min(3, missing.size())))
                            + "」未在简历中出现，建议核实是否具备，并在技能清单或项目描述中体现。"));
        }
        // 项目描述写法建议：固定内容，与是否缺失无关（规则模式下的通用改进项）
        list.add(suggestion("项目经历", "high",
                "项目描述建议按「背景—职责—技术方案—结果」组织，并补充接口耗时、QPS 或数据量等可量化结果，避免只罗列功能。"));
        // 个人信息建议：低优先级，仅作补充提示
        list.add(suggestion("个人信息", "low",
                "建议补充可实习周期、每周到岗天数与期望城市，方便 HR 安排面试。"));
        return list; // 返回已排序（按重要性）的建议列表
    }

    // 统一的建议对象构造器：固定三个字段，前端按 module/level 渲染标签与颜色
    private static Map<String, String> suggestion(String module, String level, String text) {
        Map<String, String> m = new LinkedHashMap<>(); // 用 LinkedHashMap 保证输出字段顺序稳定
        m.put("module", module); // 所属模块：技能清单 / 项目经历 / 个人信息 / 分析方式
        m.put("level", level); // 优先级：high / medium / low，决定前端标签样式
        m.put("text", text); // 建议正文
        return m; // 返回单条建议
    }

    /** 岗位未填写关键词时，从 JD 中抽取中英文技术词作为兜底。 */
    public static List<String> extractKeywords(String jd) {
        List<String> result = new ArrayList<>(); // 抽取结果，去重后最多 12 个
        if (jd == null) return result; // JD 为空时没有可抽取内容
        // 正则匹配以字母开头、后续可含字母/数字/+#.- 的连续串，命中 Java、C++、Spring Boot、Node.js 这类技术词
        var matcher = Pattern.compile("[A-Za-z][A-Za-z0-9+#.\\-]{1,}").matcher(jd);
        while (matcher.find() && result.size() < 12) { // 边找边收集，达到 12 个即停止，防止关键词过多
            String w = matcher.group(); // 取出本次匹配到的单词
            if (!result.contains(w)) result.add(w); // 去重后加入结果
        }
        return result; // 返回兜底关键词列表
    }
}
