package cn.course.airesume.resume;

import cn.course.airesume.analysis.AnalysisDao;
import cn.course.airesume.auth.AuthContext;
import cn.course.airesume.auth.LoginUser;
import cn.course.airesume.common.BizException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 简历与版本业务（FR-RESUME-01/02、FR-VERSION-01/02）。
 * 所有读写均校验数据归属当前登录用户（BR-USER-02）。
 */
@Service // 简历业务层，负责校验、组装前端结构、维护版本快照
public class ResumeService {
    private final ResumeDao resumeDao; // 简历主表与子表访问层
    private final VersionDao versionDao; // 版本表访问层
    private final AnalysisDao analysisDao; // 用于查版本来源任务对应的岗位名
    private final SensitiveInfoScanner sensitiveInfoScanner; // 敏感信息提醒扫描器
    private final ObjectMapper objectMapper; // 版本快照的 JSON 序列化/反序列化

    // 构造器注入五个依赖
    public ResumeService(ResumeDao resumeDao, VersionDao versionDao, AnalysisDao analysisDao,
                         SensitiveInfoScanner sensitiveInfoScanner, ObjectMapper objectMapper) {
        this.resumeDao = resumeDao; // 保存简历访问层
        this.versionDao = versionDao; // 保存版本访问层
        this.analysisDao = analysisDao; // 保存分析任务访问层
        this.sensitiveInfoScanner = sensitiveInfoScanner; // 保存扫描器
        this.objectMapper = objectMapper; // 保存 JSON 工具
    }

    /* ---------------- 查询 ---------------- */

    // 不分页的重载：转调带分页的版本，size 传 0 表示不分页
    public List<Map<String, Object>> list(String q) {
        return list(q, 0, 0);
    }

    /**
     * 简历列表。size ≤ 0 时返回全部（兼容既有调用）；page 从 1 开始，size 上限 200。
     */
    public List<Map<String, Object>> list(String q, int page, int size) {
        LoginUser me = AuthContext.require(); // 取登录用户，只列本人简历
        int limit = size > 0 ? Math.min(size, 200) : 0; // 限制单页上限，防止前端传超大值拖垮查询
        int offset = limit > 0 ? Math.max(0, page - 1) * limit : 0; // 页码从 1 开始，转成从 0 起算的偏移量
        return resumeDao.listByUser(me.id(), q, limit, offset).stream().map(r -> { // 查库后逐条转成前端结构
            Map<String, Object> m = toClient(r, false); // 列表页不需要明细，避免多余的子表查询
            m.put("versionCount", versionDao.countByResume(r.id())); // 补上版本数量，前端列表可直接显示
            return m; // 返回该行
        }).toList();
    }

    // 简历详情：带技能、教育、项目与敏感信息提醒
    public Map<String, Object> get(long id) {
        LoginUser me = AuthContext.require(); // 取登录用户
        ResumeDao.ResumeRow r = requireOwn(id, me); // 校验归属
        return toClient(r, true); // withDetail=true，返回完整明细
    }

    /* ---------------- 新建 / 编辑 ---------------- */

    @Transactional // 主表与三个子表的写入必须同成同败
    public Map<String, Object> save(Map<String, Object> payload) {
        LoginUser me = AuthContext.require(); // 取登录用户，新简历要绑定到该用户
        ResumeForm form = ResumeForm.from(payload); // 含字段校验，失败抛出指明字段的 BizException

        Long id = payload.get("id") == null || String.valueOf(payload.get("id")).isBlank()
                ? null : Long.valueOf(String.valueOf(payload.get("id"))); // 前端可能传空串，先判空再转型

        if (id == null) {
            long newId = resumeDao.insert(me.id(), form.name(), form.personName(), form.target(),
                    form.phone(), form.email(), form.summary(), form.completeness()); // 无 id：新增主表
            if (newId < 0) throw new BizException("保存失败，请稍后重试"); // 插入失败
            resumeDao.replaceSubModules(newId, form.educations(), form.projects(), form.skills()); // 再写三个子表
            // 新建即产生版本 1（便于后续对比基线）
            versionDao.tryInsert(uid("v"), newId, 1, null, "新建简历",
                    snapshotJson(form.summary(), form.skills(), form.projects())); // 来源任务为空，说明是手工新建
            return toClient(resumeDao.findById(newId).orElseThrow(), true); // 回读并返回完整明细
        }

        ResumeDao.ResumeRow existing = requireOwn(id, me); // 有 id：先确认简历属于本人
        resumeDao.updateContent(existing.id(), form.name(), form.personName(), form.target(),
                form.phone(), form.email(), form.summary(), form.completeness()); // 更新主表内容
        resumeDao.replaceSubModules(existing.id(), form.educations(), form.projects(), form.skills()); // 整体替换子表
        return toClient(resumeDao.findById(existing.id()).orElseThrow(), true); // 回读返回
    }

    /* ---------------- 删除 / 导出 ---------------- */

    /**
     * 删除简历：支持单份与批量，只允许删除当前用户自己的。
     * 关联的 analysis_task 是 RESTRICT 外键，必须先清理，否则数据库会拒绝删除。
     */
    @Transactional // 先删任务再删简历，两步要在一个事务里
    public Map<String, Object> deleteBatch(List<Long> ids) {
        LoginUser me = AuthContext.require(); // 取登录用户
        if (ids == null) throw new BizException("请选择要删除的简历"); // 参数缺失
        List<Long> distinct = ids.stream().filter(Objects::nonNull).distinct().toList(); // 去空去重，避免重复删除
        if (distinct.isEmpty()) throw new BizException("请选择要删除的简历"); // 去重后为空说明都是无效 id
        if (distinct.size() > 50) throw new BizException("单次最多删除 50 份简历"); // 限制单次批量规模

        int deleted = 0; // 实际删除的简历数
        int skipped = 0; // 因不存在或不属于本人而跳过的数量
        int deletedTasks = 0; // 连带删除的分析任务数
        for (Long id : distinct) {
            ResumeDao.ResumeRow r = resumeDao.findById(id).orElse(null); // 先查是否存在
            if (r == null || r.userId() != me.id()) {
                skipped++; // 不存在或非本人：跳过，不报错，便于批量操作部分成功
                continue;
            }
            deletedTasks += resumeDao.deleteAnalysesByResume(id, me.id()); // 先清关联任务，满足外键约束
            deleted += resumeDao.deleteByIdAndUser(id, me.id()); // 再删简历本身
        }
        Map<String, Object> result = new LinkedHashMap<>(); // 返回统计结果
        result.put("deleted", deleted); // 成功删除数
        result.put("skipped", skipped); // 跳过数
        result.put("deletedTasks", deletedTasks); // 连带清理的任务数
        return result; // 交给前端提示
    }

    /** 导出简历为 Markdown 或纯文本（返回内容，由前端触发浏览器下载，避免额外鉴权通道）。 */
    public Map<String, Object> export(long resumeId, String format) {
        LoginUser me = AuthContext.require(); // 取登录用户
        ResumeDao.ResumeRow r = requireOwn(resumeId, me); // 校验归属
        boolean md = !"txt".equalsIgnoreCase(format == null ? "md" : format.trim()); // 只有显式传 txt 才导出纯文本，其余一律按 Markdown
        List<String> skills = resumeDao.listSkills(resumeId); // 取技能
        List<ResumeDao.Education> edus = resumeDao.listEducation(resumeId); // 取教育经历
        List<ResumeDao.Project> projects = resumeDao.listProjects(resumeId); // 取项目经历

        String content = md
                ? exportMarkdown(r, skills, edus, projects)
                : exportPlainText(r, skills, edus, projects); // 按格式走不同的拼装方法
        Map<String, Object> out = new LinkedHashMap<>(); // 返回结构
        out.put("fileName", safeFileName(r.personName(), r.name()) + (md ? ".md" : ".txt")); // 生成安全的文件名与后缀
        out.put("format", md ? "md" : "txt"); // 回显实际导出格式
        out.put("content", content); // 正文内容，前端用它生成 Blob 下载
        return out; // 返回给控制器
    }

    // 拼装 Markdown 版简历：标题、意向、联系方式、简介、技能、教育、项目
    private String exportMarkdown(ResumeDao.ResumeRow r, List<String> skills,
                                  List<ResumeDao.Education> edus, List<ResumeDao.Project> projects) {
        StringBuilder sb = new StringBuilder(); // 逐段累加
        sb.append("# ").append(orDash(r.personName())).append("\n\n"); // 一级标题用姓名
        if (notBlank(r.target())) sb.append("> 求职意向：").append(r.target().trim()).append("\n\n"); // 引用块放求职意向
        List<String> contacts = new ArrayList<>(); // 联系方式拼成一行
        if (notBlank(r.phone())) contacts.add("电话：" + r.phone().trim()); // 有电话才加
        if (notBlank(r.email())) contacts.add("邮箱：" + r.email().trim()); // 有邮箱才加
        if (!contacts.isEmpty()) sb.append(String.join("　|　", contacts)).append("\n\n"); // 用全角竖线分隔，排版更整齐
        if (notBlank(r.summary())) sb.append("## 个人简介\n\n").append(r.summary().trim()).append("\n\n"); // 简介段落
        if (!skills.isEmpty()) {
            sb.append("## 专业技能\n\n"); // 技能小节标题
            skills.forEach(s -> sb.append("- ").append(s).append('\n')); // 每条技能一个列表项
            sb.append('\n'); // 小节后留空行
        }
        if (!edus.isEmpty()) {
            sb.append("## 教育经历\n\n"); // 教育经历小节
            for (ResumeDao.Education e : edus) {
                sb.append("- ").append(orDash(e.school())); // 学校名作为主信息
                if (notBlank(e.major())) sb.append(" · ").append(e.major().trim()); // 专业
                if (notBlank(e.degree())) sb.append(" · ").append(e.degree().trim()); // 学历
                if (notBlank(e.period())) sb.append(" · ").append(e.period().trim()); // 时间段
                if (notBlank(e.gpa())) sb.append(" · GPA ").append(e.gpa().trim()); // GPA 可选
                sb.append('\n'); // 换行进入下一条
            }
            sb.append('\n'); // 小节后留空行
        }
        if (!projects.isEmpty()) {
            sb.append("## 项目 / 实习经历\n\n"); // 项目小节
            for (ResumeDao.Project p : projects) {
                sb.append("### ").append(orDash(p.title())).append('\n'); // 每个项目用三级标题
                List<String> meta = new ArrayList<>(); // 角色与时间段合成一行斜体元信息
                if (notBlank(p.role())) meta.add(p.role().trim()); // 担任角色
                if (notBlank(p.period())) meta.add(p.period().trim()); // 时间段
                if (!meta.isEmpty()) sb.append("_").append(String.join(" · ", meta)).append("_\n\n"); // 斜体行
                if (notBlank(p.description())) sb.append(p.description().trim()).append("\n\n"); // 项目描述正文
            }
        }
        sb.append("---\n\n> 由 AI 简历优化系统导出\n"); // 页脚标注来源
        return sb.toString(); // 返回拼好的 Markdown
    }

    // 拼装纯文本版简历：用【】做小节标题，便于粘贴到任何输入框
    private String exportPlainText(ResumeDao.ResumeRow r, List<String> skills,
                                   List<ResumeDao.Education> edus, List<ResumeDao.Project> projects) {
        StringBuilder sb = new StringBuilder(); // 逐段累加
        sb.append(orDash(r.personName())).append("\n"); // 首行姓名
        if (notBlank(r.target())) sb.append("求职意向：").append(r.target().trim()).append("\n"); // 求职意向
        if (notBlank(r.phone())) sb.append("电话：").append(r.phone().trim()).append("\n"); // 电话
        if (notBlank(r.email())) sb.append("邮箱：").append(r.email().trim()).append("\n"); // 邮箱
        if (notBlank(r.summary())) sb.append("\n【个人简介】\n").append(r.summary().trim()).append("\n"); // 简介小节
        if (!skills.isEmpty()) {
            sb.append("\n【专业技能】\n"); // 技能小节
            skills.forEach(s -> sb.append("- ").append(s).append('\n')); // 每条技能一行
        }
        if (!edus.isEmpty()) {
            sb.append("\n【教育经历】\n"); // 教育小节
            for (ResumeDao.Education e : edus) {
                sb.append("- ").append(orDash(e.school())); // 学校名
                if (notBlank(e.major())) sb.append(" ").append(e.major().trim()); // 专业用空格分隔
                if (notBlank(e.degree())) sb.append(" ").append(e.degree().trim()); // 学历
                if (notBlank(e.period())) sb.append(" ").append(e.period().trim()); // 时间段
                sb.append('\n'); // 换行
            }
        }
        if (!projects.isEmpty()) {
            sb.append("\n【项目 / 实习经历】\n"); // 项目小节
            for (ResumeDao.Project p : projects) {
                sb.append(orDash(p.title())); // 项目名
                if (notBlank(p.period())) sb.append("（").append(p.period().trim()).append("）"); // 时间段放全角括号里
                sb.append('\n'); // 换行
                if (notBlank(p.description())) sb.append(p.description().trim()).append('\n'); // 描述正文
                sb.append('\n'); // 项目之间留空行
            }
        }
        return sb.toString().trim() + "\n"; // 去掉尾部多余空白，末尾统一补一个换行
    }

    /** 文件名去掉路径分隔符等非法字符，避免浏览器保存失败。 */
    private static String safeFileName(String personName, String resumeName) {
        String base = notBlank(personName) ? personName.trim() : orDash(resumeName); // 优先用姓名做文件名，其次用简历名称
        String cleaned = base.replaceAll("[\\\\/:*?\"<>|\\s]+", "_"); // 把路径分隔符、通配符与空白统一替换成下划线
        if (cleaned.length() > 40) cleaned = cleaned.substring(0, 40); // 截断，避免文件名过长
        return cleaned.isEmpty() ? "resume" : cleaned; // 全被过滤掉时给个默认名
    }

    // 非空判断（null 或全空白都算空）
    private static boolean notBlank(String s) { return s != null && !s.isBlank(); }

    // 空值转占位文字，导出时空字段不会留下空白
    private static String orDash(String s) { return notBlank(s) ? s.trim() : "（未填写）"; }

    /* ---------------- 版本 ---------------- */

    // 版本列表：返回简历本身与全部历史版本
    public Map<String, Object> listVersions(long resumeId) {
        LoginUser me = AuthContext.require(); // 取登录用户
        ResumeDao.ResumeRow r = requireOwn(resumeId, me); // 校验归属
        List<Map<String, Object>> versions = versionDao.listByResume(resumeId).stream()
                .map(this::versionToClient).toList(); // 逐条转成前端结构
        Map<String, Object> result = new LinkedHashMap<>(); // 返回结构
        result.put("resume", toClient(r, true)); // 当前简历明细，供版本页顶部展示
        result.put("versions", versions); // 历史版本列表
        return result; // 返回给控制器
    }

    // 版本对比：取两个版本号对应的快照返回给前端做差异展示
    public Map<String, Object> compare(long resumeId, int a, int b) {
        LoginUser me = AuthContext.require(); // 取登录用户
        requireOwn(resumeId, me); // 校验简历归属
        VersionDao.VersionRow va = versionDao.findByVersion(resumeId, a)
                .orElseThrow(() -> new BizException("所选版本不存在")); // 版本 a 必须存在
        VersionDao.VersionRow vb = versionDao.findByVersion(resumeId, b)
                .orElseThrow(() -> new BizException("所选版本不存在")); // 版本 b 必须存在
        Map<String, Object> result = new LinkedHashMap<>(); // 返回结构
        result.put("a", versionToClient(va)); // 左侧版本
        result.put("b", versionToClient(vb)); // 右侧版本
        return result; // 交给前端做对比渲染
    }

    /**
     * 采纳分析建议生成新版本（FR-VERSION-01）：
     * 版本号 = 当前最大版本号 + 1，唯一键冲突时拒绝；原版本只读不受影响。
     */
    @Transactional // 版本记录、子表替换、主表版本号推进必须同成同败
    public Map<String, Object> createVersionFromAnalysis(long resumeId, String sourceTaskId,
                                                         String note, String summary,
                                                         List<String> skills,
                                                         List<ResumeDao.Project> projects) {
        LoginUser me = AuthContext.require(); // 取登录用户
        ResumeDao.ResumeRow r = requireOwn(resumeId, me); // 校验简历归属
        if (note == null || note.isBlank()) throw new BizException("请填写本次修改说明"); // 说明必填，便于日后回看
        if (note.trim().length() > 200) throw new BizException("修改说明不能超过 200 字"); // 与库字段长度对齐
        skills = distinctSkills(skills); // 技能先去重，避免触发唯一键冲突

        int next = versionDao.maxVersion(resumeId) + 1; // 新版本号取当前最大值加一
        String snapshot = snapshotJson(summary == null ? "" : summary, skills, projects); // 生成不可变快照
        if (!versionDao.tryInsert(uid("v"), resumeId, next, sourceTaskId, note.trim(), snapshot)) {
            // 并发下版本号冲突：拒绝并提示刷新（BR-VERSION-01）
            throw new BizException("版本保存冲突，请刷新页面后重试");
        }
        resumeDao.replaceSkillsAndProjects(resumeId, projects, skills); // 采纳后覆盖技能与项目（教育经历保留）
        int completeness = ResumeForm.completeness(r.name(), r.target(), r.phone(), r.email(),
                summary, resumeDao.listEducation(resumeId).size(), projects.size(), skills.size()); // 重新计算完整度
        resumeDao.applyVersion(resumeId, summary == null ? "" : summary, next, completeness); // 主表同步简介、版本号与完整度
        return toClient(resumeDao.findById(resumeId).orElseThrow(), true); // 返回采纳后的最新简历
    }

    /** 新建简历时生成版本 1 快照（供外部复用）。 */
    public String snapshotJson(String summary, List<String> skills, List<ResumeDao.Project> projects) {
        try {
            Map<String, Object> snap = new LinkedHashMap<>(); // 快照对象
            snap.put("summary", summary == null ? "" : summary); // 自我评价
            snap.put("skills", skills == null ? List.of() : skills); // 技能列表，null 转空列表
            List<Map<String, String>> ps = new ArrayList<>(); // 项目只保留标题与描述，控制快照体积
            if (projects != null) {
                for (ResumeDao.Project p : projects) {
                    ps.add(Map.of("title", p.title() == null ? "" : p.title(),
                                  "desc", p.description() == null ? "" : p.description())); // Map.of 不允许 null，必须提前转空串
                }
            }
            snap.put("projects", ps); // 项目列表
            return objectMapper.writeValueAsString(snap); // 序列化成 JSON 字符串存库
        } catch (Exception e) {
            throw new IllegalStateException("版本快照序列化失败", e); // 序列化失败属于内部错误，抛未检查异常
        }
    }

    /* ---------------- 内部工具 ---------------- */

    // 归属校验：简历必须存在且属于当前用户
    public ResumeDao.ResumeRow requireOwn(long resumeId, LoginUser me) {
        ResumeDao.ResumeRow r = resumeDao.findById(resumeId)
                .orElseThrow(() -> new BizException("简历不存在")); // 不存在直接报错
        if (r.userId() != me.id()) throw new BizException("无权访问该简历"); // 存在但非本人：按越权拒绝
        return r; // 校验通过返回简历行
    }

    /** 事务内锁定并校验归属：用于发起分析时串行化同一简历的并发请求（BR-ANALYSIS-02）。 */
    public ResumeDao.ResumeRow requireOwnForUpdate(long resumeId, LoginUser me) {
        ResumeDao.ResumeRow r = resumeDao.findByIdForUpdate(resumeId)
                .orElseThrow(() -> new BizException("简历不存在")); // 加行锁查询，锁随事务释放
        if (r.userId() != me.id()) throw new BizException("无权访问该简历"); // 同样要做归属校验
        return r; // 返回被锁定的简历行
    }

    // 简历行转前端结构；withDetail 决定是否附带技能、教育、项目与敏感信息提醒
    private Map<String, Object> toClient(ResumeDao.ResumeRow r, boolean withDetail) {
        Map<String, Object> m = new LinkedHashMap<>(); // 保证字段顺序稳定
        m.put("id", String.valueOf(r.id())); // 主键转字符串，避免前端精度问题
        m.put("name", r.name()); // 简历名称
        m.put("personName", r.personName()); // 姓名
        m.put("target", r.target()); // 求职意向
        m.put("phone", r.phone() == null ? "" : r.phone()); // 电话空值转空串
        m.put("email", r.email() == null ? "" : r.email()); // 邮箱空值转空串
        m.put("summary", r.summary() == null ? "" : r.summary()); // 简介空值转空串
        m.put("version", r.version()); // 当前版本号
        m.put("completeness", r.completeness()); // 完整度评分
        m.put("updatedAt", r.updatedAt()); // 已格式化的更新时间
        if (withDetail) {
            m.put("skills", resumeDao.listSkills(r.id())); // 技能列表
            m.put("education", resumeDao.listEducation(r.id()).stream().map(e -> { // 教育经历逐条转对象
                Map<String, Object> em = new LinkedHashMap<String, Object>(); // 单条教育经历
                em.put("school", nullToEmpty(e.school())); // 学校
                em.put("major", nullToEmpty(e.major())); // 专业
                em.put("degree", nullToEmpty(e.degree())); // 学历
                em.put("period", nullToEmpty(e.period())); // 时间段
                em.put("gpa", nullToEmpty(e.gpa())); // GPA
                return em; // 返回该条
            }).toList());
            List<ResumeDao.Project> projects = resumeDao.listProjects(r.id()); // 项目经历，扫描敏感信息时还要复用
            m.put("projects", projects.stream().map(p -> { // 项目逐条转对象
                Map<String, Object> pm = new LinkedHashMap<String, Object>(); // 单个项目
                pm.put("title", nullToEmpty(p.title())); // 项目名称
                pm.put("role", nullToEmpty(p.role())); // 担任角色
                pm.put("period", nullToEmpty(p.period())); // 时间段
                pm.put("desc", nullToEmpty(p.description())); // 描述（前端字段名用 desc）
                return pm; // 返回该项目
            }).toList());
            // 敏感信息提醒（FR-RESUME-03）：只提示不阻断，返回脱敏示例而非完整号码
            m.put("sensitiveWarnings", sensitiveInfoScanner.scan(r.phone(), r.summary(), projects));
        }
        return m; // 返回组装结果
    }

    // 版本行转前端结构，快照字符串要反序列化成对象
    private Map<String, Object> versionToClient(VersionDao.VersionRow v) {
        Map<String, Object> m = new LinkedHashMap<>(); // 保证字段顺序稳定
        m.put("id", v.id()); // 版本主键
        m.put("resumeId", String.valueOf(v.resumeId())); // 所属简历
        m.put("version", v.version()); // 版本号
        m.put("createdAt", v.createdAt()); // 创建时间
        m.put("sourceTaskId", v.sourceTaskId()); // 来源分析任务（手工新建时为空）
        m.put("note", v.note()); // 修改说明
        try {
            m.put("snapshot", objectMapper.readValue(v.snapshotJson(), new TypeReference<Map<String, Object>>() {})); // 快照 JSON 转成 Map 给前端直接用
        } catch (Exception e) {
            m.put("snapshot", Map.of("summary", "", "skills", List.of(), "projects", List.of())); // 快照损坏时给空结构，避免整个接口失败
        }
        // 关联来源分析任务的岗位名称，便于版本列表展示来源
        m.put("sourceTask", v.sourceTaskId() == null ? null
                : analysisDao.findJobTitleById(v.sourceTaskId()).orElse(null)); // 任务不存在时返回 null
        return m; // 返回组装结果
    }

    // 生成带前缀的短 id：前缀 + UUID 去横线后的前 16 位
    public static String uid(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    /** 技能去重（大小写不敏感），与 uk_resume_skill 约束配合，避免采纳版本时插入重复技能。 */
    static List<String> distinctSkills(List<String> skills) {
        if (skills == null) return new ArrayList<>(); // null 转空列表，后续逻辑无需判空
        Set<String> seen = new HashSet<>(); // 已出现的技能（小写形式）
        List<String> result = new ArrayList<>(); // 去重后的结果
        for (String raw : skills) {
            String s = raw == null ? "" : raw.trim(); // 去空格，null 转空串
            if (!s.isEmpty() && seen.add(s.toLowerCase(Locale.ROOT))) result.add(s); // 先判重再加，保留首次出现的写法
        }
        return result; // 返回去重结果
    }

    // null 转空串，供组装前端对象时统一处理可选字段
    static String nullToEmpty(String s) { return s == null ? "" : s; }
}
