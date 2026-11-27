package cn.course.airesume.resume;

// 断言工具
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
// Mockito 参数匹配器：any / anyLong / anyString 分别匹配任意值、任意 long、任意字符串
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
// eq：精确匹配某个值
import static org.mockito.ArgumentMatchers.eq;
// mock：创建替身对象
import static org.mockito.Mockito.mock;
// never：验证某方法从未被调用
import static org.mockito.Mockito.never;
// verify：验证调用确实发生
import static org.mockito.Mockito.verify;
// when：设定替身返回值
import static org.mockito.Mockito.when;

// 分析任务 DAO：删除简历前要先清掉关联任务
import cn.course.airesume.analysis.AnalysisDao;
// ThreadLocal 登录上下文
import cn.course.airesume.auth.AuthContext;
// 登录用户模型
import cn.course.airesume.auth.LoginUser;
// 业务异常
import cn.course.airesume.common.BizException;
// Jackson 对象映射（服务构造器需要）
import com.fasterxml.jackson.databind.ObjectMapper;
// List / Map / Optional 三种容器
import java.util.List;
import java.util.Map;
import java.util.Optional;
// 生命周期钩子与用例标注
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 简历删除与导出的业务规则：归属校验、关联清理、导出内容与文件名。 */
// 简历删除与导出的业务规则测试：依赖全部用 Mock，不连数据库
class ResumeServiceTest {

    // 简历 DAO 替身
    private ResumeDao resumeDao;
    // 版本 DAO 替身
    private VersionDao versionDao;
    // 被测服务
    private ResumeService service;
    // 模拟已登录用户（id=1）
    private final LoginUser me = new LoginUser(1L, "linzhiyuan", "林知远", "STUDENT", "ACTIVE");

    // @BeforeEach：搭替身与登录上下文
    @BeforeEach
    void setUp() {
        // Mock 出简历 DAO
        resumeDao = mock(ResumeDao.class);
        // Mock 出简历版本 DAO
        versionDao = mock(VersionDao.class);
        // Mock 出分析任务 DAO（删除简历时要靠它清任务）
        AnalysisDao analysisDao = mock(AnalysisDao.class);
        // Mock 出敏感信息扫描器（本组用例不关心脱敏）
        SensitiveInfoScanner scanner = mock(SensitiveInfoScanner.class);
        // 构造被测服务：四个替身 + 真实 ObjectMapper
        service = new ResumeService(resumeDao, versionDao, analysisDao, scanner, new ObjectMapper());
        // 模拟拦截器已把当前用户放入 ThreadLocal
        AuthContext.set(me);
    }

    // @AfterEach：清理登录上下文
    @AfterEach
    void tearDown() {
        // 清空当前用户，避免用例之间互相影响
        AuthContext.clear();
    }

    // 构造一行简历记录的辅助方法
    private ResumeDao.ResumeRow row(long id, long userId) {
        // id 与所属用户由调用方指定
        return new ResumeDao.ResumeRow(id, userId, "后端开发实习 · 主简历", "林知远",
                // 联系方式与个人信息给固定值
                "Java 后端开发实习生", "13812345678", "linzhiyuan@example.com",
                // 简介、版本号 3、完整度 92、更新时间
                "软件工程本科在读，熟悉 Spring Boot 与 MySQL。", 3, 92, "2026-11-17 10:00");
    }

    // 为「完整简历」准备好所有子查询的返回值
    private void stubFullResume() {
        // 技能两项
        when(resumeDao.listSkills(anyLong())).thenReturn(List.of("Java", "Spring Boot"));
        // 教育经历一条
        when(resumeDao.listEducation(anyLong())).thenReturn(List.of(
                // 用真实 Education 记录构造
                new ResumeDao.Education(0, "江南大学", "软件工程", "本科", "2022.09 - 2026.06", "3.7")));
        // 项目经历一条
        when(resumeDao.listProjects(anyLong())).thenReturn(List.of(
                // 用真实 Project 记录构造
                new ResumeDao.Project(0, "校园二手交易平台", "后端负责人", "2025.03 - 2025.09", "负责订单模块。")));
    }

    // ---------------- 导出相关用例 ----------------
    /* ---------------- 导出 ---------------- */

    // 导出 Markdown 必须包含各个分节
    @Test
    @DisplayName("导出 Markdown：包含姓名、意向、联系方式、技能与项目")
    void exportMarkdownContainsAllSections() {
        // findById 返回自己的简历（userId=1）
        when(resumeDao.findById(10L)).thenReturn(Optional.of(row(10L, me.id())));
        // 准备子表数据
        stubFullResume();

        // 导出 markdown
        Map<String, Object> out = service.export(10L, "md");
        // 取出正文内容
        String content = String.valueOf(out.get("content"));

        // 一级标题是姓名
        assertTrue(content.contains("# 林知远"), content);
        // 含求职意向
        assertTrue(content.contains("Java 后端开发实习生"), content);
        // 含手机号
        assertTrue(content.contains("13812345678"), content);
        // 含「专业技能」二级标题
        assertTrue(content.contains("## 专业技能"), content);
        // 含具体技能
        assertTrue(content.contains("Spring Boot"), content);
        // 含「项目 / 实习经历」二级标题
        assertTrue(content.contains("## 项目 / 实习经历"), content);
        // format 字段回显为 md
        assertEquals("md", out.get("format"));
        // 文件名以 .md 结尾
        assertTrue(String.valueOf(out.get("fileName")).endsWith(".md"), String.valueOf(out.get("fileName")));
    }

    // 导出纯文本时不能用 Markdown 标记
    @Test
    @DisplayName("导出纯文本：format=txt 时用不含 Markdown 标记的排版")
    void exportPlainText() {
        // findById 返回自己的简历
        when(resumeDao.findById(10L)).thenReturn(Optional.of(row(10L, me.id())));
        // 准备子表数据
        stubFullResume();

        // 导出 txt
        Map<String, Object> out = service.export(10L, "txt");
        // 取出正文
        String content = String.valueOf(out.get("content"));

        // 分节标题换成【】形式
        assertTrue(content.contains("【专业技能】"), content);
        // 不应出现 ## 这类 Markdown 标记
        assertFalse(content.contains("## "), content);
        // format 字段回显为 txt
        assertEquals("txt", out.get("format"));
    }

    // 导出他人简历必须拒绝
    @Test
    @DisplayName("导出他人简历被拒绝")
    void exportOthersResumeIsRejected() {
        // 99 号简历属于用户 2
        when(resumeDao.findById(99L)).thenReturn(Optional.of(row(99L, 2L)));
        // 调用导出
        BizException e = assertThrows(BizException.class, () -> service.export(99L, "md"));
        // 提示含「无权」
        assertTrue(e.getMessage().contains("无权"), e.getMessage());
    }

    // 导出文件名要去掉非法字符
    @Test
    @DisplayName("导出文件名去掉路径分隔符等非法字符")
    void exportFileNameIsSanitized() {
        // 构造一份名称里带 / 与 : 的简历
        when(resumeDao.findById(10L)).thenReturn(Optional.of(new ResumeDao.ResumeRow(
                // 简报名为「a/b:c」、姓名为「张/三」
                10L, me.id(), "a/b:c", "张/三", "Java", "", "", "", 1, 50, "2026-11-17 10:00")));
        // 准备子表数据
        stubFullResume();

        // 导出后取文件名
        String fileName = String.valueOf(service.export(10L, "md").get("fileName"));
        // 文件名不含路径分隔符
        assertFalse(fileName.contains("/"), fileName);
        // 文件名不含盘符冒号
        assertFalse(fileName.contains(":"), fileName);
    }

    // ---------------- 删除相关用例 ----------------
    /* ---------------- 删除 ---------------- */

    // 删除自己的简历：先清分析任务再删简历
    @Test
    @DisplayName("删除自己的简历：先清关联分析任务，再删简历")
    void deleteOwnResumeCleansTasksFirst() {
        // findById 返回自己的简历
        when(resumeDao.findById(10L)).thenReturn(Optional.of(row(10L, me.id())));
        // 假设该简历关联 2 条分析任务
        when(resumeDao.deleteAnalysesByResume(10L, me.id())).thenReturn(2);
        // 删除简历影响 1 行
        when(resumeDao.deleteByIdAndUser(10L, me.id())).thenReturn(1);

        // 批量删除（只传 1 个 id）
        Map<String, Object> out = service.deleteBatch(List.of(10L));

        // deleted=1
        assertEquals(1, out.get("deleted"));
        // deletedTasks=2，说明关联任务被清理
        assertEquals(2, out.get("deletedTasks"));
        // skipped=0，没有跳过任何 id
        assertEquals(0, out.get("skipped"));
        // 验证确实调用了「按简历清任务」
        verify(resumeDao).deleteAnalysesByResume(10L, me.id());
        // 验证确实调用了「按 id + 用户删除简历」
        verify(resumeDao).deleteByIdAndUser(10L, me.id());
    }

    // 删除他人简历被跳过
    @Test
    @DisplayName("删除他人简历被跳过，不会执行删除语句")
    void deleteOthersResumeIsSkipped() {
        // 99 号简历属于用户 2
        when(resumeDao.findById(99L)).thenReturn(Optional.of(row(99L, 2L)));

        // 批量删除
        Map<String, Object> out = service.deleteBatch(List.of(99L));

        // deleted=0
        assertEquals(0, out.get("deleted"));
        // skipped=1，说明被归属校验拦住
        assertEquals(1, out.get("skipped"));
        // 任何删除语句都不应执行
        verify(resumeDao, never()).deleteByIdAndUser(anyLong(), anyLong());
        // 也不应清理他人简历的分析任务
        verify(resumeDao, never()).deleteAnalysesByResume(anyLong(), anyLong());
    }

    // 不存在的 id 计入 skipped，不影响其他 id
    @Test
    @DisplayName("不存在的 id 计入 skipped，不影响其他 id")
    void deleteMissingResumeIsSkipped() {
        // 10 号存在且属于自己
        when(resumeDao.findById(10L)).thenReturn(Optional.of(row(10L, me.id())));
        // 77 号不存在
        when(resumeDao.findById(77L)).thenReturn(Optional.empty());
        // 删除 10 号影响 1 行
        when(resumeDao.deleteByIdAndUser(10L, me.id())).thenReturn(1);

        // 一次传两个 id
        Map<String, Object> out = service.deleteBatch(List.of(10L, 77L));

        // 存在的那份被删除
        assertEquals(1, out.get("deleted"));
        // 不存在的那份计为跳过
        assertEquals(1, out.get("skipped"));
    }

    // 空列表与超量都拒绝
    @Test
    @DisplayName("空列表与超过 50 份都拒绝")
    void deleteRejectsEmptyAndTooMany() {
        // 空列表
        assertThrows(BizException.class, () -> service.deleteBatch(List.of()));
        // 构造 51 个 id（上限 50）
        List<Long> tooMany = java.util.stream.LongStream.rangeClosed(1, 51).boxed().toList();
        // 超量应被拒绝
        BizException e = assertThrows(BizException.class, () -> service.deleteBatch(tooMany));
        // 提示里给出上限 50
        assertTrue(e.getMessage().contains("50"), e.getMessage());
    }

    // 未登录时不允许删除
    @Test
    @DisplayName("未登录时不允许删除")
    void deleteRequiresLogin() {
        // 清空登录态
        AuthContext.clear();
        // 应抛业务异常
        assertThrows(BizException.class, () -> service.deleteBatch(List.of(10L)));
    }
}
