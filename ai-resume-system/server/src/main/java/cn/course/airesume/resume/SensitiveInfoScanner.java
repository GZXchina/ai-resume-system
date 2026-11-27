package cn.course.airesume.resume;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 敏感信息脱敏提醒（FR-RESUME-03）。
 * 扫描简历中的手机号、身份证号、银行卡号，只返回「类型 + 字段 + 脱敏示例 + 建议」，
 * 不回传完整号码，也不阻断保存；命中结果随简历详情一起返回给前端提示。
 */
@Component // 无状态组件，可安全地被多处复用
public class SensitiveInfoScanner {

    // 命中结果：类型、所在字段、脱敏示例、修改建议（刻意不含完整号码）
    public record Finding(String type, String field, String masked, String advice) {}

    // 手机号正则：前后不能紧邻数字，避免从更长的数字串里截出错号
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    // 候选号码正则：前后不能是字母数字，匹配 17 位数字 + 校验位，或 16~19 位纯数字（含银行卡）
    private static final Pattern CANDIDATE = Pattern.compile("(?<![0-9A-Za-z])(?:\\d{17}[0-9Xx]|\\d{16,19})(?![0-9A-Za-z])");
    // 生日解析格式：严格模式下 2 月 30 日这类非法日期会直接解析失败，用于排除非身份证的长数字
    private static final DateTimeFormatter BIRTH = DateTimeFormatter.ofPattern("uuuuMMdd")
            .withResolverStyle(ResolverStyle.STRICT);

    /** 扫描一份简历；field 用于告诉学生问题出现在哪一块。 */
    public List<Finding> scan(String phone, String summary, List<ResumeDao.Project> projects) {
        List<Finding> findings = new ArrayList<>(); // 收集所有命中项
        Map<String, Boolean> seen = new LinkedHashMap<>(); // 已出现的「类型+脱敏值」组合，用于跨字段去重
        scanText("联系电话", phone, findings, seen); // 先扫联系电话字段
        scanText("个人简介", summary, findings, seen); // 再扫个人简介
        if (projects != null) {
            for (ResumeDao.Project p : projects) {
                String label = p.title() == null || p.title().isBlank()
                        ? "项目/实习经历" : "项目经历「" + p.title().trim() + "」"; // 用项目名做定位标签，没有名字则用通用标签
                scanText(label, p.description(), findings, seen); // 扫描项目描述
            }
        }
        return findings; // 返回命中列表，空列表表示没有发现问题
    }

    // 扫描一段文本，命中手机号或长数字时生成脱敏提示
    private void scanText(String field, String text, List<Finding> out, Map<String, Boolean> seen) {
        if (text == null || text.isBlank()) return; // 空字段直接跳过

        Matcher pm = PHONE.matcher(text); // 先匹配手机号
        while (pm.find()) {
            String v = pm.group(); // 命中的完整号码
            add(out, seen, new Finding("手机号", field, v.substring(0, 3) + "****" + v.substring(7),
                    "公开投递的简历建议使用「138****8888」形式，完整号码在面试沟通时再提供。")); // 保留前 3 后 4 位做示例
        }

        Matcher cm = CANDIDATE.matcher(text); // 再匹配身份证/银行卡候选
        while (cm.find()) {
            String v = cm.group(); // 命中的长数字串
            if (v.length() == 18 && looksLikeIdCard(v)) {
                add(out, seen, new Finding("身份证号", field,
                        v.substring(0, 6) + "********" + v.substring(14),
                        "简历中不建议出现完整身份证号，建议删除或只保留后四位。")); // 保留地区码与后四位
            } else if (v.length() >= 16 && v.length() <= 19) {
                add(out, seen, new Finding("银行卡号", field,
                        v.substring(0, 4) + " **** **** " + v.substring(v.length() - 4),
                        "简历中不建议出现银行卡号，建议删除；入职材料再单独提供。")); // 保留前 4 后 4 位
            }
        }
    }

    // 去重后追加：同一字段同一号码只提示一次
    private static void add(List<Finding> out, Map<String, Boolean> seen, Finding f) {
        String key = f.type() + "|" + f.masked(); // 用类型加脱敏值做唯一键
        if (seen.putIfAbsent(key, Boolean.TRUE) == null) out.add(f); // 之前没出现过才加入结果
    }

    /** 18 位号码是否像身份证：省级代码 11~82 且第 7~14 位为合法生日。 */
    private static boolean looksLikeIdCard(String v) {
        try {
            int province = Integer.parseInt(v.substring(0, 2)); // 前两位是省级行政区代码
            if (province < 11 || province > 82) return false; // 超出范围说明不是身份证
            LocalDate.parse(v.substring(6, 14), BIRTH); // 第 7~14 位应为合法生日，非法日期会抛出异常
            return true; // 两项都通过才认定为身份证
        } catch (NumberFormatException | DateTimeParseException e) {
            return false; // 解析失败一律不算身份证，避免误报
        }
    }
}
