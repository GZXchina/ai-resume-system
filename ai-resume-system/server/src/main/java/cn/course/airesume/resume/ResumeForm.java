package cn.course.airesume.resume;

import cn.course.airesume.common.BizException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 简历表单解析与校验（BR-RESUME-01/02）：
 * 必填：简历名称、姓名、求职意向；至少一条教育经历与一条项目/实习经历（与原型校验口径一致）。
 * 长度：简历名称 ≤ 50 字，姓名 ≤ 20 字，求职意向 ≤ 50 字，单条经历描述 ≤ 1000 字。
 */
public record ResumeForm(String name, String personName, String target, String phone, String email,
                         String summary, List<ResumeDao.Education> educations,
                         List<ResumeDao.Project> projects, List<String> skills, int completeness) {

    // 从请求 payload 解析出规范化表单，并在解析过程中完成全部校验
    public static ResumeForm from(Map<String, Object> p) {
        String name = str(p.get("name")); // 简历名称
        String personName = str(p.get("personName")); // 姓名
        String target = str(p.get("target")); // 求职意向
        String phone = str(p.get("phone")); // 联系电话
        String email = str(p.get("email")); // 邮箱
        String summary = str(p.get("summary")); // 个人简介

        if (name.isEmpty()) throw new BizException("简历名称不能为空"); // 名称必填
        if (name.length() > 50) throw new BizException("简历名称不能超过 50 字"); // 与库字段长度对齐
        if (personName.isEmpty()) throw new BizException("姓名不能为空"); // 姓名必填
        if (personName.length() > 20) throw new BizException("姓名不能超过 20 字"); // 与库字段长度对齐
        if (target.isEmpty()) throw new BizException("求职意向不能为空"); // 求职意向必填
        if (target.length() > 50) throw new BizException("求职意向不能超过 50 字"); // 与库字段长度对齐
        if (phone.length() > 20) throw new BizException("联系电话不能超过 20 字"); // 电话可选，但超长拒绝
        if (email.length() > 60) throw new BizException("邮箱不能超过 60 字"); // 邮箱可选，但超长拒绝
        // summary 落库为 TEXT（上限 65535 字节），这里按字符数兜底，避免超长写入失败
        if (summary.length() > 5000) throw new BizException("个人简介不能超过 5000 字");

        List<ResumeDao.Education> edus = new ArrayList<>(); // 规范化后的教育经历
        for (Object o : listOf(p.get("education"))) { // 前端传的是对象数组
            if (o instanceof Map<?, ?> m) { // 只处理对象元素，忽略异常结构
                edus.add(new ResumeDao.Education(0, // id 传 0，真正入库时由数据库生成
                        cut(str(m.get("school")), 80, "学校名称"), // 逐字段限长并转字符串
                        cut(str(m.get("major")), 80, "专业名称"),
                        cut(str(m.get("degree")), 20, "学历"),
                        cut(str(m.get("period")), 40, "教育时间段"),
                        cut(str(m.get("gpa")), 20, "GPA")));
            }
        }
        List<ResumeDao.Project> projects = new ArrayList<>(); // 规范化后的项目经历
        for (Object o : listOf(p.get("projects"))) {
            if (o instanceof Map<?, ?> m) {
                projects.add(new ResumeDao.Project(0,
                        cut(str(m.get("title")), 80, "项目名称"), // 项目名称限长
                        cut(str(m.get("role")), 40, "担任角色"), // 角色限长
                        cut(str(m.get("period")), 40, "项目时间段"), // 时间段限长
                        cut(str(m.get("desc")), 1000, "经历描述"))); // 描述上限 1000 字，与分析口径一致
            }
        }
        List<String> skills = new ArrayList<>(); // 去重后的技能标签
        Set<String> seenSkills = new HashSet<>(); // 已出现的技能（小写形式），用于去重
        for (Object o : listOf(p.get("skills"))) {
            String s = cut(str(o), 50, "技能"); // 单个技能限长
            if (!s.isEmpty() && seenSkills.add(s.toLowerCase(Locale.ROOT))) skills.add(s); // 大小写不敏感去重，保留原大小写
        }

        if (edus.isEmpty()) throw new BizException("请至少填写一条教育经历"); // 业务规则下限
        if (projects.isEmpty()) throw new BizException("请至少填写一条项目/实习经历"); // 业务规则下限

        int completeness = completeness(name, target, phone, email, summary,
                edus.size(), projects.size(), skills.size()); // 按字段齐备程度计算完整度
        return new ResumeForm(name, personName, target, phone, email, summary,
                edus, projects, skills, completeness); // 返回不可变表单对象
    }

    /** 完整度评分（与原接口径一致，满分 100）。 */
    public static int completeness(String name, String target, String phone, String email,
                                   String summary, int eduCount, int projectCount, int skillCount) {
        int s = 0; // 累计得分
        if (name != null && !name.isEmpty()) s += 10; // 简历名称
        if (target != null && !target.isEmpty()) s += 10; // 求职意向
        if (phone != null && !phone.isEmpty()) s += 5; // 联系电话
        if (email != null && !email.isEmpty()) s += 5; // 邮箱
        if (summary != null && summary.length() >= 20) s += 15; // 简介要达到 20 字才算有效填写
        if (eduCount > 0) s += 20; // 有教育经历
        if (projectCount > 0) s += 25; // 有项目经历（权重最高，最能体现竞争力）
        if (skillCount >= 3) s += 15; // 技能至少三条才算达标
        return Math.min(100, s); // 封顶 100，防止后续调整权重时溢出
    }

    // 任意对象转去空格字符串，null 视为空串
    private static String str(Object o) { return o == null ? "" : String.valueOf(o).trim(); }

    // 安全地把字段当成列表用：不是列表就返回空列表，避免 ClassCastException
    @SuppressWarnings("unchecked")
    private static List<Object> listOf(Object o) {
        return o instanceof List ? (List<Object>) o : List.of(); // 这里的强转需要抑制编译器警告
    }

    // 超长即抛业务异常，异常信息里带上字段中文名，便于前端提示
    private static String cut(String s, int max, String field) {
        if (s.length() > max) throw new BizException(field + "不能超过 " + max + " 字");
        return s; // 未超长原样返回
    }
}
