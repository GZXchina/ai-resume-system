package cn.course.airesume.customapi;

// 断言工具
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
// Mockito 参数匹配器：any / anyInt / anyLong / anyString 匹配任意值，eq 精确匹配
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
// mock：创建替身
import static org.mockito.Mockito.mock;
// never：验证从未调用
import static org.mockito.Mockito.never;
// verify：验证调用
import static org.mockito.Mockito.verify;
// when：设定替身返回值
import static org.mockito.Mockito.when;

// 真实的加解密工具（这里不用替身，直接验证密文行为）
import cn.course.airesume.analysis.AiKeyCipher;
// ThreadLocal 登录上下文
import cn.course.airesume.auth.AuthContext;
// 登录用户模型
import cn.course.airesume.auth.LoginUser;
// 业务异常
import cn.course.airesume.common.BizException;
// Jackson 对象映射
import com.fasterxml.jackson.databind.ObjectMapper;
// 有序 Map / List / Map / Optional
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
// 生命周期与用例标注
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
// ArgumentCaptor：捕获调用时实际传入的参数，供断言使用
import org.mockito.ArgumentCaptor;

/**
 * 自定义 API 配置服务单元测试（v2.0）：覆盖字段校验、分组/标签规整、超时与重试边界、
 * 同名与数量上限、归属校验、复制命名与调用参数组装。
 */
// 自定义 API 配置服务测试：DAO 与调用器用替身，加解密用真实实现
class UserApiConfigServiceTest {

    // DAO 替身
    private UserApiConfigDao dao;
    // 调用器替身
    private UserApiInvokeService invoker;
    // 被测服务
    private UserApiConfigService service;
    // 真实的密钥加解密工具
    private AiKeyCipher cipher;

    // 固定的登录用户，供所有用例复用
    private static final LoginUser STUDENT = new LoginUser(1L, "linzhiyuan", "林知远", "STUDENT", "ACTIVE");

    // @BeforeEach：每个用例都从干净对象开始
    @BeforeEach
    void setUp() {
        // Mock 出 DAO
        dao = mock(UserApiConfigDao.class);
        // Mock 出调用器
        invoker = mock(UserApiInvokeService.class);
        // 用固定字符串构造真实加解密工具
        cipher = new AiKeyCipher("unit-test-secret-key");
        // 组装被测服务（DAO / 调用器 / mapper / cipher）
        service = new UserApiConfigService(dao, invoker, new ObjectMapper(), cipher);
        // 设置登录用户，服务层据此取 userId
        AuthContext.set(STUDENT);
    }

    // @AfterEach：清理登录上下文
    @AfterEach
    void tearDown() {
        // 清空当前用户
        AuthContext.clear();
    }

    // ---------------- 辅助方法 ----------------
    /* ---------------- 辅助 ---------------- */

    // 构造一份「越界」的合法请求体：超时与重试都故意给大值
    private static Map<String, Object> payload(String name, String url) {
        // 有序 Map 承载字段
        Map<String, Object> m = new LinkedHashMap<>();
        // 配置名称
        m.put("name", name);
        // 方法用小写 get，用于验证会被转成大写
        m.put("method", "get");
        // 目标地址
        m.put("url", url);
        // 分组名
        m.put("group", "测试组");
        // 标签串故意混用中英文逗号并带重复项
        m.put("tags", "简历,测试，简历");
        // 一个普通请求头
        m.put("headers", List.of(Map.of("name", "X-Trace", "value", "t-1")));
        // 一个 number 类型参数，带默认值
        m.put("params", List.of(Map.of("name", "page", "type", "number", "defaultValue", "1")));
        // 请求体类型为 json
        m.put("bodyType", "json");
        // 请求体
        m.put("body", "{\"a\":1}");
        // 超时给 999999，越界
        m.put("timeoutMs", 999999);
        // 重试给 9，越界
        m.put("retries", 9);
        return m;
    }

    // 构造一行数据库记录的辅助方法
    private static UserApiConfigDao.Row row(long id, long userId, String name) {
        // 前五个参数：id、用户、名称、方法、地址
        return new UserApiConfigDao.Row(id, userId, name, "GET", "https://api.example.com/v1",
                // 接着是 headers_json、params_json、bodyType、body、分组、标签、超时、重试、enabled
                "[]", "[]", "none", "", "默认分组", "", 15000, 0, true,
                // 最后是创建/更新时间与 extra_json
                "2026-11-15 10:00", "2026-11-15 10:00", null);
    }

    // 打桩 insert：无论参数是什么都返回指定新 id
    private void stubInsert(long newId) {
        // insert 参数很多，用 anyString 等匹配器占位
        when(dao.insert(eq(1L), anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(), eq(true), any()))
                // 返回新建记录的 id
                .thenReturn(newId);
    }

    // ---------------- 创建与规整 ----------------
    /* ---------------- 创建与规整 ---------------- */

    // 创建时的字段规整：方法大写、标签去重、超时与重试钳制
    @Test
    @DisplayName("创建：方法转大写、标签去重、超时与重试被限制在边界内")
    void createNormalizesConfig() {
        // 当前用户配置数为 0（未超上限）
        when(dao.countByUser(1L)).thenReturn(0);
        // 同名配置不存在
        when(dao.countByName(1L, "配置A")).thenReturn(0);
        // insert 返回 10
        stubInsert(10L);
        // 查回插入后的记录（已是规整后的值）
        when(dao.findById(10L)).thenReturn(Optional.of(new UserApiConfigDao.Row(
                // 名称与方法
                10L, 1L, "配置A", "GET", "https://api.example.com/v1",
                // headers_json：值已补 enabled 字段
                "[{\"name\":\"X-Trace\",\"value\":\"t-1\",\"enabled\":true}]",
                // params_json 同理
                "[{\"name\":\"page\",\"type\":\"number\",\"enabled\":true}]",
                // bodyType、body、分组、标签、超时 60000、重试 3、enabled
                "json", "{\"a\":1}", "测试组", "简历,测试", 60000, 3, true,
                // 时间与 extra_json
                "2026-11-15 10:00", "2026-11-15 10:00", null)));

        // 保存
        Map<String, Object> out = service.save(payload("配置A", "https://api.example.com/v1"));

        // id 统一以字符串返回给前端
        assertEquals("10", out.get("id"));
        // 方法被转成大写
        assertEquals("GET", out.get("method"));
        // 标签按中英文逗号拆分并去重（「简历」只留一个）
        assertEquals(List.of("简历", "测试"), out.get("tags"));
        // 超时被钳制到上限 60000
        assertEquals(60000, out.get("timeoutMs"), "超时应被限制到 60000");
        // 重试被钳制到上限 3
        assertEquals(3, out.get("retries"), "重试应被限制到 3");

        // 验证 insert 收到的是规整后的值
        verify(dao).insert(eq(1L), eq("配置A"), eq("GET"), eq("https://api.example.com/v1"),
                // 头部与参数 JSON
                anyString(), anyString(), eq("json"), eq("{\"a\":1}"), eq("测试组"), eq("简历,测试"),
                // 超时、重试、enabled
                eq(60000), eq(3), eq(true), anyString());
    }

    // 名称为空必须被拒绝
    @Test
    @DisplayName("创建：名称为空被拒绝")
    void blankNameRejected() {
        // 名称是两个空格
        assertThrows(BizException.class, () -> service.save(payload("  ", "https://api.example.com/v1")));
        // 校验失败时 insert 不应被调用
        verify(dao, never()).insert(anyLong(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(),
                // anyBoolean 未静态导入，需写全限定名
                org.mockito.ArgumentMatchers.anyBoolean(), anyString());
    }

    // 请求方法不在白名单必须被拒绝
    @Test
    @DisplayName("创建：请求方法不在白名单被拒绝")
    void invalidMethodRejected() {
        // 正常草稿
        Map<String, Object> p = payload("配置B", "https://api.example.com/v1");
        // 方法改成 FETCH
        p.put("method", "FETCH");
        // 应被拒绝
        assertThrows(BizException.class, () -> service.save(p));
    }

    // 地址格式校验
    @Test
    @DisplayName("创建：地址缺少协议或主机、包含空白均被拒绝")
    void invalidUrlRejected() {
        // 缺少协议头
        assertThrows(BizException.class, () -> service.save(payload("配置C", "api.example.com/v1")));
        // ftp 协议不在白名单
        assertThrows(BizException.class, () -> service.save(payload("配置C", "ftp://api.example.com")));
        // 地址中间带空格
        assertThrows(BizException.class, () -> service.save(payload("配置C", "https://api.example.com/a b")));
    }

    // 请求头校验
    @Test
    @DisplayName("创建：请求头名称非法或试图覆盖系统头被拒绝")
    void invalidHeadersRejected() {
        // 头名称带空格
        Map<String, Object> badName = payload("配置D", "https://api.example.com/v1");
        // Bad Header 含空格，非法
        badName.put("headers", List.of(Map.of("name", "Bad Header", "value", "1")));
        // 应被拒绝
        assertThrows(BizException.class, () -> service.save(badName));

        // 试图覆盖 Host 头
        Map<String, Object> hostHeader = payload("配置D", "https://api.example.com/v1");
        // Host 由底层 HTTP 客户端管理，不允许用户覆盖
        hostHeader.put("headers", List.of(Map.of("name", "Host", "value", "evil.example.com")));
        // 应被拒绝
        assertThrows(BizException.class, () -> service.save(hostHeader));
    }

    // 参数校验
    @Test
    @DisplayName("创建：参数类型不合法或 number 参数值非数字被拒绝")
    void invalidParamsRejected() {
        // 类型给 date
        Map<String, Object> badType = payload("配置E", "https://api.example.com/v1");
        // date 不在参数类型白名单
        badType.put("params", List.of(Map.of("name", "x", "type", "date")));
        // 应被拒绝
        assertThrows(BizException.class, () -> service.save(badType));

        // number 参数给非数字值
        Map<String, Object> badNumber = payload("配置E", "https://api.example.com/v1");
        // value=abc
        badNumber.put("params", List.of(Map.of("name", "page", "type", "number", "value", "abc")));
        // 应被拒绝
        assertThrows(BizException.class, () -> service.save(badNumber));
    }

    // 请求体是 JSON 但不是合法 JSON 必须被拒绝
    @Test
    @DisplayName("创建：请求体声明为 JSON 但不是合法 JSON 时被拒绝")
    void invalidJsonBodyRejected() {
        // 正常草稿
        Map<String, Object> p = payload("配置F", "https://api.example.com/v1");
        // 非法 JSON
        p.put("body", "{name:}");
        // 应被拒绝
        assertThrows(BizException.class, () -> service.save(p));
    }

    // 同名与数量上限
    @Test
    @DisplayName("创建：同名配置与数量上限均被拒绝")
    void duplicateNameAndLimitRejected() {
        // 配置数为 0
        when(dao.countByUser(1L)).thenReturn(0);
        // 同名已存在 1 条
        when(dao.countByName(1L, "配置A")).thenReturn(1);
        // 同名应被拒绝
        assertThrows(BizException.class, () -> service.save(payload("配置A", "https://api.example.com/v1")));

        // 配置数达到上限
        when(dao.countByUser(1L)).thenReturn(UserApiConfigService.MAX_PER_USER);
        // 保存新配置
        BizException e = assertThrows(BizException.class,
                // 名称不重复，仅数量超限
                () -> service.save(payload("配置G", "https://api.example.com/v1")));
        // 提示里含「上限」
        assertTrue(e.getMessage().contains("上限"));
    }

    // ---------------- 更新、复制与删除 ----------------
    /* ---------------- 更新、复制与删除 ---------------- */

    // 更新他人配置必须被拒绝
    @Test
    @DisplayName("更新：非本人配置被拒绝")
    void updateOtherUserConfigRejected() {
        // 5 号配置属于用户 2
        when(dao.findById(5L)).thenReturn(Optional.of(row(5L, 2L, "别人的配置")));
        // 带 id 保存即走更新分支，应被归属校验拦住
        assertThrows(BizException.class, () -> service.save(withId(payload("别人的配置", "https://api.example.com/v1"), 5L)));
        // 校验失败时 update 不应被调用
        verify(dao, never()).update(anyLong(), anyLong(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyString(), anyString(), anyString(),
                // anyBoolean 需写全限定名
                anyInt(), anyInt(), org.mockito.ArgumentMatchers.anyBoolean(), anyString());
    }

    // 更新本人配置可正常写入
    @Test
    @DisplayName("更新：本人配置正常写入，空 id 之外字段不影响归属")
    void updateOwnConfig() {
        // 7 号属于自己的旧配置
        when(dao.findById(7L)).thenReturn(Optional.of(row(7L, 1L, "旧名称")));
        // 新名称未被占用
        when(dao.countByName(1L, "新名称")).thenReturn(0);
        // update 影响 1 行
        when(dao.update(eq(7L), eq(1L), eq("新名称"), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(),
                // anyBoolean 需写全限定名
                org.mockito.ArgumentMatchers.anyBoolean(), anyString())).thenReturn(1);
        // 更新后重新查回，返回新名称
        when(dao.findById(7L)).thenReturn(Optional.of(row(7L, 1L, "新名称")));

        // 带 id 保存走更新分支
        Map<String, Object> out = service.save(withId(payload("新名称", "https://api.example.com/v1"), 7L));
        // id 保持不变
        assertEquals("7", out.get("id"));
        // 名称已更新
        assertEquals("新名称", out.get("name"));
    }

    // 复制配置：自动命名与上限校验
    @Test
    @DisplayName("复制：名称自动追加「副本」，超过上限时拒绝")
    void duplicateConfig() {
        // 3 号配置属于自己的「配置A」
        when(dao.findById(3L)).thenReturn(Optional.of(row(3L, 1L, "配置A")));
        // 当前已有 1 条配置
        when(dao.countByUser(1L)).thenReturn(1);
        // 「配置A 副本」这个名称还没被占用
        when(dao.countByName(1L, "配置A 副本")).thenReturn(0);
        // insert 返回 11
        stubInsert(11L);
        // 查回副本
        when(dao.findById(11L)).thenReturn(Optional.of(row(11L, 1L, "配置A 副本")));

        // 复制
        Map<String, Object> copy = service.duplicate(3L);
        // 副本名称自动追加「副本」
        assertEquals("配置A 副本", copy.get("name"));

        // 配置数达到上限
        when(dao.countByUser(1L)).thenReturn(UserApiConfigService.MAX_PER_USER);
        // 此时复制应被拒绝
        assertThrows(BizException.class, () -> service.duplicate(3L));
    }

    // 删除的归属校验
    @Test
    @DisplayName("删除：非本人配置被拒绝，本人配置正常删除")
    void removeRequiresOwnership() {
        // 9 号属于用户 2
        when(dao.findById(9L)).thenReturn(Optional.of(row(9L, 2L, "别人的配置")));
        // 删除他人配置应被拒绝
        assertThrows(BizException.class, () -> service.remove(9L));

        // 8 号属于自己的配置
        when(dao.findById(8L)).thenReturn(Optional.of(row(8L, 1L, "我的配置")));
        // 删除影响 1 行
        when(dao.delete(8L, 1L)).thenReturn(1);
        // 删除
        service.remove(8L);
        // 验证删除时带上 userId，避免误删他人数据
        verify(dao).delete(8L, 1L);
    }

    // ---------------- 测试与调用 ----------------
    /* ---------------- 测试与调用 ---------------- */

    // 草稿测试：默认值参与拼接、自动补公共请求头
    @Test
    @DisplayName("测试：默认值参与拼接，自动补 Content-Type 与 Accept")
    void testBuildsRequestFromDraft() {
        // 调用器固定返回成功
        when(invoker.execute(any())).thenReturn(Map.of("ok", true));

        // 草稿：地址指向具体路径
        Map<String, Object> p = payload("临时测试", "https://api.example.com/v1/items");
        // 参数带默认值 2
        p.put("params", List.of(Map.of("name", "page", "type", "number", "defaultValue", "2")));
        // 测试草稿（不落库）
        service.test(p);

        // 捕获传给调用器的请求对象
        ArgumentCaptor<UserApiInvokeService.Request> captor =
                // 按 Request 类型创建捕获器
                ArgumentCaptor.forClass(UserApiInvokeService.Request.class);
        // 验证调用并捕获参数
        verify(invoker).execute(captor.capture());
        // 取出捕获到的请求
        UserApiInvokeService.Request req = captor.getValue();
        // 方法被转为大写 GET
        assertEquals("GET", req.method());
        // 地址原样
        assertEquals("https://api.example.com/v1/items", req.url());
        // 参数默认值参与拼接
        assertEquals("2", req.queryParams().get("page"));
        // 请求体原样传递
        assertEquals("{\"a\":1}", req.body());
        // JSON 请求体自动补 Content-Type
        assertTrue(req.headers().get("Content-Type").startsWith("application/json"));
        // 自动补 Accept 头
        assertTrue(req.headers().containsKey("Accept"));
        // 普通头原样带出
        assertEquals("t-1", req.headers().get("X-Trace"));
    }

    // 调用已保存配置：先校验启用状态，再组装请求
    @Test
    @DisplayName("调用：已停用的配置被拒绝，启用配置按保存内容调用")
    void invokeChecksEnabledAndBuildsRequest() {
        // 4 号配置为停用状态
        when(dao.findById(4L)).thenReturn(Optional.of(new UserApiConfigDao.Row(
                // 名称「已停用」、enabled=false
                4L, 1L, "已停用", "POST", "https://api.example.com/v1",
                // 头部与参数为空
                "[]", "[]", "none", "", "默认分组", "", 15000, 0, false,
                // 时间与 extra_json
                "2026-11-15 10:00", "2026-11-15 10:00", null)));
        // 调用停用配置应被拒绝
        assertThrows(BizException.class, () -> service.invoke(4L, Map.of()));

        // 6 号配置为启用状态
        when(dao.findById(6L)).thenReturn(Optional.of(new UserApiConfigDao.Row(
                // 名称「已启用」
                6L, 1L, "已启用", "POST", "https://api.example.com/v1",
                // 参数带默认值 1
                "[]", "[{\"name\":\"page\",\"type\":\"number\",\"defaultValue\":\"1\",\"enabled\":true}]",
                // 超时 15000、重试 1、enabled=true
                "none", "", "默认分组", "", 15000, 1, true,
                // 时间与 extra_json
                "2026-11-15 10:00", "2026-11-15 10:00", null)));
        // 调用器固定返回成功
        when(invoker.execute(any())).thenReturn(Map.of("ok", true));

        // 调用时把 page 覆盖为 3
        service.invoke(6L, Map.of("params", Map.of("page", "3")));

        // 捕获请求
        ArgumentCaptor<UserApiInvokeService.Request> captor =
                // 按 Request 类型创建捕获器
                ArgumentCaptor.forClass(UserApiInvokeService.Request.class);
        // 验证调用
        verify(invoker).execute(captor.capture());
        // 覆盖值生效
        assertEquals("3", captor.getValue().queryParams().get("page"));
        // 重试次数取保存时的值 1
        assertEquals(1, captor.getValue().retries());
    }


    // ---------------- 模型扩展（v2.6） ----------------
    /* ---------------- 模型扩展（v2.6） ---------------- */

    // OpenAI 格式：地址自动补 /chat/completions
    @Test
    @DisplayName("模型：OpenAI 格式自动补 /chat/completions")
    void openAiFormatAppendsPath() {
        // 调用器固定返回成功
        when(invoker.execute(any())).thenReturn(Map.of("ok", true));
        // 草稿地址是 base 地址
        Map<String, Object> p = payload("模型配置", "https://api.example.com/v1");
        // extra 指定 openai 格式、模型 ID，fullUrl=false 表示需要补路径
        p.put("extra", Map.of("apiFormat", "openai", "modelId", "gpt-4o-mini", "fullUrl", false));

        // 测试草稿
        service.test(p);

        // 捕获请求
        ArgumentCaptor<UserApiInvokeService.Request> captor =
                // 按 Request 类型创建捕获器
                ArgumentCaptor.forClass(UserApiInvokeService.Request.class);
        // 验证调用
        verify(invoker).execute(captor.capture());
        // 最终地址补上了 /chat/completions
        assertEquals("https://api.example.com/v1/chat/completions", captor.getValue().url());
    }

    // 请求体里的模型占位符自动替换成真实模型 ID
    @Test
    @DisplayName("模型：请求体占位符自动替换为真实模型 ID")
    void openAiReplacesModelPlaceholderInBody() {
        // 调用器固定返回成功
        when(invoker.execute(any())).thenReturn(Map.of("ok", true));
        // 草稿
        Map<String, Object> p = payload("占位符配置", "https://api.example.com/v1");
        // 改为 POST
        p.put("method", "post");
        // 请求体里模型 ID 位置写的是提示语占位符
        p.put("body", "{\"model\":\"在此填写模型 ID\",\"messages\":[]}");
        // extra 指定 openai 格式与模型 ID
        p.put("extra", Map.of("apiFormat", "openai", "modelId", "gpt-4o-mini"));

        // 测试草稿
        service.test(p);

        // 捕获请求
        ArgumentCaptor<UserApiInvokeService.Request> captor =
                // 按 Request 类型创建捕获器
                ArgumentCaptor.forClass(UserApiInvokeService.Request.class);
        // 验证调用
        verify(invoker).execute(captor.capture());
        // 模型 ID 已被替换
        assertTrue(captor.getValue().body().contains("\"model\":\"gpt-4o-mini\""));
        // 占位符已消失
        assertFalse(captor.getValue().body().contains("在此填写模型 ID"));
    }

    // 完整 URL 与通用格式都保持原地址不变
    @Test
    @DisplayName("模型：完整 URL 与通用格式都保持原地址")
    void fullUrlAndGenericKeepUrl() {
        // 调用器固定返回成功
        when(invoker.execute(any())).thenReturn(Map.of("ok", true));

        // 完整地址 + fullUrl=true
        Map<String, Object> p1 = payload("完整地址", "https://api.example.com/v1/chat/completions");
        // 标记用户填的已是完整地址
        p1.put("extra", Map.of("apiFormat", "openai", "modelId", "m", "fullUrl", true));
        // 测试
        service.test(p1);

        // 通用格式的接口
        Map<String, Object> p2 = payload("通用接口", "https://api.example.com/v1/items");
        // apiFormat=generic
        p2.put("extra", Map.of("apiFormat", "generic"));
        // 测试
        service.test(p2);

        // 捕获请求
        ArgumentCaptor<UserApiInvokeService.Request> captor =
                // 按 Request 类型创建捕获器
                ArgumentCaptor.forClass(UserApiInvokeService.Request.class);
        // 验证被调用 2 次
        verify(invoker, org.mockito.Mockito.times(2)).execute(captor.capture());
        // 第一次：完整地址不被追加路径
        assertEquals("https://api.example.com/v1/chat/completions", captor.getAllValues().get(0).url());
        // 第二次：通用格式地址也保持不变
        assertEquals("https://api.example.com/v1/items", captor.getAllValues().get(1).url());
    }

    // OpenAI 格式缺少模型 ID 必须被拒绝
    @Test
    @DisplayName("模型：OpenAI 格式缺少模型 ID 被拒绝")
    void openAiRequiresModelId() {
        // 草稿
        Map<String, Object> p = payload("缺少模型", "https://api.example.com/v1");
        // 只给格式、不给模型 ID
        p.put("extra", Map.of("apiFormat", "openai"));
        // 应被拒绝
        assertThrows(BizException.class, () -> service.test(p));
    }

    // 模型扩展字段落库并在回显中返回
    @Test
    @DisplayName("模型：扩展字段落库并在回显中返回")
    void extraPersistedAndReturned() {
        // 配置数为 0
        when(dao.countByUser(1L)).thenReturn(0);
        // 名称未占用
        when(dao.countByName(1L, "模型配置")).thenReturn(0);
        // insert 返回 12
        stubInsert(12L);
        // 模拟落库后的 extra_json
        String extraJson = "{\"apiFormat\":\"openai\",\"fullUrl\":false,\"modelId\":\"gpt-4o-mini\","
                // 含格式、是否完整地址、模型 ID
                + "\"displayName\":\"GPT-4o mini\",\"modelSeries\":\"openai\",\"contextTokens\":128000,"
                // 展示名、系列、上下文、最大输出、工具轮数、图片输入
                + "\"maxOutputTokens\":16000,\"toolRounds\":500,\"supportsImage\":true}";
        // 查回该行
        when(dao.findById(12L)).thenReturn(Optional.of(new UserApiConfigDao.Row(
                // 名称、方法、地址
                12L, 1L, "模型配置", "POST", "https://api.example.com/v1",
                // headers、params、bodyType、body、分组、标签
                "[]", "[]", "json", "{\"model\":\"gpt-4o-mini\"}", "默认分组", "",
                // 超时、重试、enabled、时间、extra_json
                15000, 0, true, "2026-11-22 10:00", "2026-11-22 10:00", extraJson)));

        // 草稿
        Map<String, Object> p = payload("模型配置", "https://api.example.com/v1");
        // 改为 POST
        p.put("method", "post");
        // extra 里混用简写与数字
        p.put("extra", Map.of(
                // 格式与模型 ID
                "apiFormat", "openai", "fullUrl", false, "modelId", "gpt-4o-mini",
                // 展示名与系列
                "displayName", "GPT-4o mini", "modelSeries", "openai",
                // 上下文用 128k 简写，最大输出用数字
                "contextTokens", "128k", "maxOutputTokens", 16000,
                // 工具轮数与图片输入能力
                "toolRounds", 500, "supportsImage", true));

        // 保存
        Map<String, Object> out = service.save(p);

        // 捕获 extra_json 参数
        ArgumentCaptor<String> extra = ArgumentCaptor.forClass(String.class);
        // 验证 insert 收到的是规整后的值
        verify(dao).insert(eq(1L), eq("模型配置"), eq("POST"), eq("https://api.example.com/v1"),
                // 头部、参数、bodyType、body、分组、标签
                anyString(), anyString(), eq("json"), eq("{\"a\":1}"), eq("测试组"), eq("简历,测试"),
                // 超时、重试、enabled，最后是 extra_json
                eq(60000), eq(3), eq(true), extra.capture());
        // extra 里含模型 ID
        assertTrue(extra.getValue().contains("\"modelId\":\"gpt-4o-mini\""));
        // 128k 被换算成 128000
        assertTrue(extra.getValue().contains("\"contextTokens\":128000"), "128k 应转换为 128000");
        // 最大输出保持 16000
        assertTrue(extra.getValue().contains("\"maxOutputTokens\":16000"));

        // 关闭泛型转换的未检查警告
        @SuppressWarnings("unchecked")
        // 取回显的 extra
        Map<String, Object> returned = (Map<String, Object>) out.get("extra");
        // 格式回显为 openai
        assertEquals("openai", returned.get("apiFormat"));
        // 模型 ID 回显
        assertEquals("gpt-4o-mini", returned.get("modelId"));
        // 展示名回显
        assertEquals("GPT-4o mini", returned.get("displayName"));
        // 图片输入能力回显
        assertEquals(true, returned.get("supportsImage"));
    }

    // Token 简写解析与非法值拒绝
    @Test
    @DisplayName("模型：Token 简写可解析，非法值被拒绝")
    void tokenShorthandAndInvalidValue() {
        // 配置数为 0
        when(dao.countByUser(1L)).thenReturn(0);
        // 名称未占用
        when(dao.countByName(1L, "Token配置")).thenReturn(0);
        // insert 返回 13
        stubInsert(13L);
        // 查回该行（extra 为空）
        when(dao.findById(13L)).thenReturn(Optional.of(row(13L, 1L, "Token配置")));
        // 草稿
        Map<String, Object> p = payload("Token配置", "https://api.example.com/v1");
        // 上下文写 1M，最大输出写 4k
        p.put("extra", Map.of("apiFormat", "generic", "contextTokens", "1M", "maxOutputTokens", "4k"));
        // 保存
        service.save(p);

        // 捕获 extra_json
        ArgumentCaptor<String> extra = ArgumentCaptor.forClass(String.class);
        // 验证 insert
        verify(dao).insert(anyLong(), anyString(), anyString(), anyString(), anyString(), anyString(),
                // 参数占位
                anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(),
                // anyBoolean 需写全限定名
                org.mockito.ArgumentMatchers.anyBoolean(), extra.capture());
        // 1M 换算成 1000000
        assertTrue(extra.getValue().contains("\"contextTokens\":1000000"));
        // 4k 换算成 4000
        assertTrue(extra.getValue().contains("\"maxOutputTokens\":4000"));

        // 非法 Token 简写
        Map<String, Object> bad = payload("非法Token", "https://api.example.com/v1");
        // 「很多」无法解析成数字
        bad.put("extra", Map.of("apiFormat", "generic", "contextTokens", "很多"));
        // 应被拒绝
        assertThrows(BizException.class, () -> service.save(bad));
    }

    // 旧配置没有 extra 时按通用格式回显默认值
    @Test
    @DisplayName("模型：旧配置没有 extra 时按通用格式回显默认值")
    void legacyConfigDefaultsToGeneric() {
        // 14 号旧配置，extra_json 为 null
        when(dao.findById(14L)).thenReturn(Optional.of(row(14L, 1L, "旧配置")));
        // 读取详情
        Map<String, Object> out = service.get(14L);
        // 关闭泛型警告
        @SuppressWarnings("unchecked")
        // 取 extra
        Map<String, Object> extra = (Map<String, Object>) out.get("extra");
        // 默认格式为 generic
        assertEquals("generic", extra.get("apiFormat"));
        // 模型 ID 为空串
        assertEquals("", extra.get("modelId"));
        // 上下文为 0
        assertEquals(0, extra.get("contextTokens"));
    }

    // 侦测模型：解析 /models 响应并推断系列与能力
    @Test
    // 方法级关闭泛型警告
    @SuppressWarnings("unchecked")
    @DisplayName("侦测：解析 /models、转换地址并推断系列与能力")
    void discoverModelsParsesList() {
        // 调用器返回 /models 的响应
        when(invoker.execute(any())).thenReturn(Map.of(
                // ok=true
                "ok", true,
                // 响应体含三个模型
                "body", "{\"data\":[{\"id\":\"cn:glm-5.3-flash\"},"
                        // 第二个模型带上下文长度
                        + "{\"id\":\"gpt-4o\",\"context_length\":128000},"
                        // 第三个是视觉模型
                        + "{\"id\":\"cn:glm-4.6v\"}]}",
                // 耗时 12ms
                "durationMs", 12));
        // 请求体只给地址与密钥
        Map<String, Object> p = new LinkedHashMap<>();
        // 用户填的是 chat/completions 地址
        p.put("url", "http://ai-gateway.example.com/v1/chat/completions");
        // 明文密钥，服务应转成 Bearer
        p.put("apiKey", "wbk-test-key");

        // 侦测模型
        Map<String, Object> out = service.discoverModels(p);

        // 捕获请求
        ArgumentCaptor<UserApiInvokeService.Request> captor =
                // 按 Request 类型创建捕获器
                ArgumentCaptor.forClass(UserApiInvokeService.Request.class);
        // 验证调用
        verify(invoker).execute(captor.capture());
        // 地址被改写为 /models
        assertEquals("http://ai-gateway.example.com/v1/models", captor.getValue().url());
        // 自动带上 Bearer 鉴权
        assertEquals("Bearer wbk-test-key", captor.getValue().headers().get("Authorization"));
        // 共解析出 3 个模型
        assertEquals(3, out.get("modelCount"));

        // 取模型数组
        List<Map<String, Object>> models = (List<Map<String, Object>>) out.get("models");
        // 第一个是 cn:glm-4.6v
        Map<String, Object> glm46v = models.get(0);
        // id 原样保留
        assertEquals("cn:glm-4.6v", glm46v.get("id"));
        // 按前缀推断系列为 zhipu
        assertEquals("zhipu", glm46v.get("series"));
        // 模型名含 v，推断支持图片输入
        assertEquals(true, glm46v.get("supportsImage"));
        // 找出 gpt-4o 那一项
        Map<String, Object> gpt = models.stream()
                // 找不到就抛异常，避免空指针
                .filter((m) -> "gpt-4o".equals(m.get("id"))).findFirst().orElseThrow();
        // 系列推断为 openai
        assertEquals("openai", gpt.get("series"));
        // 从 context_length 解析出 128000
        assertEquals(128000, gpt.get("contextTokens"));
        // 支持图片
        assertEquals(true, gpt.get("supportsImage"));
    }

    // ---------------- 请求头加密（v2.1） ----------------
    /* ---------------- 请求头加密（v2.1） ---------------- */

    // 构造带敏感头与普通头的请求体
    private static Map<String, Object> headerPayload(String name, String url) {
        // 基于标准 payload 改造
        Map<String, Object> p = payload(name, url);
        // 两个请求头
        p.put("headers", List.of(
                // 敏感头，值应被加密
                Map.of("name", "Authorization", "value", "Bearer super-secret-123"),
                // 普通头，值保持明文
                Map.of("name", "X-Trace", "value", "trace-1")));
        // 返回构造好的请求体
        return p;
    }

    // 创建时请求头值以密文落库
    @Test
    @DisplayName("加密：请求头值以 enc:v1: 密文落库，明文不出现在 SQL 参数中")
    void headersEncryptedOnCreate() {
        // 配置数为 0
        when(dao.countByUser(1L)).thenReturn(0);
        // 名称未占用
        when(dao.countByName(1L, "加密配置")).thenReturn(0);
        // insert 返回 11
        stubInsert(11L);
        // 模拟落库后的 headers_json（值已是密文）
        String stored = "[{\"name\":\"Authorization\",\"value\":\"" + cipher.encrypt("Bearer super-secret-123")
                // 拼上密文后继续，模拟服务端加密结果
                + "\",\"enabled\":true}]";
        // 查回该行
        when(dao.findById(11L)).thenReturn(Optional.of(new UserApiConfigDao.Row(
                // 名称、方法、地址、headers_json
                11L, 1L, "加密配置", "GET", "https://api.example.com/v1", stored, "[]",
                // params、bodyType、body、分组、标签、超时、重试、enabled
                "none", "", "测试组", "简历,测试", 15000, 0, true,
                // 时间与 extra_json
                "2026-11-16 10:00", "2026-11-16 10:00", null)));

        // 保存
        service.save(headerPayload("加密配置", "https://api.example.com/v1"));

        // 捕获 headers_json 参数
        ArgumentCaptor<String> headers = ArgumentCaptor.forClass(String.class);
        // 验证 insert 收到的值
        verify(dao).insert(eq(1L), eq("加密配置"), eq("GET"), eq("https://api.example.com/v1"),
                // 头部、参数、bodyType、body、分组、标签
                headers.capture(), anyString(), eq("json"), eq("{\"a\":1}"), eq("测试组"), eq("简历,测试"),
                // 超时、重试、enabled、extra
                anyInt(), anyInt(), eq(true), anyString());
        // 值已加密
        assertTrue(headers.getValue().contains("enc:v1:"), "请求头值应加密落库");
        // 头名称保持明文，便于界面展示
        assertTrue(headers.getValue().contains("X-Trace"), "请求头名称保持明文以便展示");
        // 明文不得写入数据库
        assertFalse(headers.getValue().contains("super-secret-123"), "明文不得写入数据库");
    }

    // 回显时敏感头只返回掩码
    @Test
    @DisplayName("回显：敏感头只返回掩码，普通头返回明文")
    void sensitiveHeaderMaskedOnRead() {
        // 模拟两条头：敏感头加密、普通头明文
        String stored = "[{\"name\":\"Authorization\",\"value\":\"" + cipher.encrypt("Bearer abcdefghijkl")
                // 普通头值 trace-9
                + "\",\"enabled\":true},{\"name\":\"X-Trace\",\"value\":\"trace-9\",\"enabled\":true}]";
        // 查回该行
        when(dao.findById(2L)).thenReturn(Optional.of(new UserApiConfigDao.Row(
                // 名称、方法、地址、headers_json
                2L, 1L, "回显配置", "GET", "https://api.example.com/v1", stored, "[]",
                // params、bodyType、body、分组、标签、超时、重试、enabled
                "none", "", "默认分组", "", 15000, 0, true,
                // 时间与 extra_json
                "2026-11-16 10:00", "2026-11-16 10:00", null)));

        // 读取详情
        Map<String, Object> out = service.get(2L);
        // 关闭泛型警告
        @SuppressWarnings("unchecked")
        // 取请求头列表
        List<Map<String, Object>> headers = (List<Map<String, Object>>) out.get("headers");
        // 第一条是敏感头
        Map<String, Object> auth = headers.get(0);
        // 回显为掩码
        assertEquals("Bear****ijkl", auth.get("value"));
        // 标记 masked=true
        assertEquals(true, auth.get("masked"));
        // 掩码里不含明文片段
        assertFalse(String.valueOf(auth.get("value")).contains("abcdefghijkl"));
        // 普通头原样返回
        assertEquals("trace-9", headers.get(1).get("value"));
        // 普通头不标记 masked
        assertEquals(false, headers.get(1).get("masked"));
    }

    // 沿用：keep=true 时解密原密文再重新加密
    @Test
    @DisplayName("沿用：keep=true 时解密原密文重新加密，明文不丢失")
    // 声明抛出异常：下面要用 ObjectMapper 解析未检查异常
    void keepReusesStoredHeaderValue() throws Exception {
        // 库里存的密文
        String stored = "[{\"name\":\"Authorization\",\"value\":\"" + cipher.encrypt("Bearer keep-me-please")
                // 拼上密文
                + "\",\"enabled\":true}]";
        // 查回该行
        when(dao.findById(3L)).thenReturn(Optional.of(new UserApiConfigDao.Row(
                // 名称、方法、地址、headers_json
                3L, 1L, "改配置", "GET", "https://api.example.com/v1", stored, "[]",
                // params、bodyType、body、分组、标签、超时、重试、enabled
                "none", "", "默认分组", "", 15000, 0, true,
                // 时间与 extra_json
                "2026-11-16 10:00", "2026-11-16 10:00", null)));
        // update 影响 1 行
        when(dao.update(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(),
                // 参数占位
                anyString(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt(),
                // anyBoolean 需写全限定名
                org.mockito.ArgumentMatchers.anyBoolean(), anyString())).thenReturn(1);

        // 草稿
        Map<String, Object> p = payload("改配置", "https://api.example.com/v1");
        // 敏感头留空并置 keep=true
        p.put("headers", List.of(Map.of("name", "Authorization", "value", "", "keep", true)));
        // 带 id 保存，走更新分支
        service.save(withId(p, 3L));

        // 捕获 headers_json
        ArgumentCaptor<String> headers = ArgumentCaptor.forClass(String.class);
        // 验证 update 收到的值
        verify(dao).update(eq(3L), eq(1L), eq("改配置"), eq("GET"), eq("https://api.example.com/v1"),
                // 头部、参数、bodyType、body、分组、标签
                headers.capture(), anyString(), eq("json"), eq("{\"a\":1}"), eq("测试组"), eq("简历,测试"),
                // 超时、重试、enabled、extra
                eq(60000), eq(3), eq(true), anyString());
        // 仍是密文
        assertTrue(headers.getValue().contains("enc:v1:"));
        // 重写后不含明文
        assertFalse(headers.getValue().contains("keep-me-please"), "重写后仍是密文");
        // 从 JSON 里取出密文值
        String storedValue = new ObjectMapper().readTree(headers.getValue()).get(0).get("value").asText();
        // 解密后等于原明文，说明沿用成功
        assertEquals("Bearer keep-me-please", cipher.decrypt(storedValue));
    }

    // 原配置没有该请求头时，keep 无法沿用
    @Test
    @DisplayName("沿用：原配置没有该请求头时要求重新填写")
    void keepWithoutStoredValueRejected() {
        // 5 号配置的 headers_json 为空数组
        when(dao.findById(5L)).thenReturn(Optional.of(row(5L, 1L, "空配置")));
        // 草稿
        Map<String, Object> p = payload("空配置", "https://api.example.com/v1");
        // 敏感头留空并置 keep=true
        p.put("headers", List.of(Map.of("name", "Authorization", "value", "", "keep", true)));
        // 没有可沿用的值，应要求重新填写
        assertThrows(BizException.class, () -> service.save(withId(p, 5L)));
    }

    // 历史明文请求头仍可正常读取与调用
    @Test
    @DisplayName("兼容：历史明文请求头可正常读取并调用")
    void legacyPlainHeaderStillWorks() {
        // 历史配置：请求头是明文
        when(dao.findById(7L)).thenReturn(Optional.of(new UserApiConfigDao.Row(
                // 名称、方法、地址
                7L, 1L, "历史配置", "GET", "https://api.example.com/v1",
                // headers_json 明文
                "[{\"name\":\"X-Trace\",\"value\":\"legacy-1\",\"enabled\":true}]", "[]",
                // params、bodyType、body、分组、标签、超时、重试、enabled
                "none", "", "默认分组", "", 15000, 0, true,
                // 时间与 extra_json
                "2026-11-16 10:00", "2026-11-16 10:00", null)));
        // 调用器固定返回成功
        when(invoker.execute(any())).thenReturn(Map.of("ok", true));

        // 调用该配置
        service.invoke(7L, Map.of());

        // 捕获请求
        ArgumentCaptor<UserApiInvokeService.Request> captor =
                // 按 Request 类型创建捕获器
                ArgumentCaptor.forClass(UserApiInvokeService.Request.class);
        // 验证调用
        verify(invoker).execute(captor.capture());
        // 明文头被原样带出，兼容历史数据
        assertEquals("legacy-1", captor.getValue().headers().get("X-Trace"));
    }

    // 启动时把历史明文请求头加密写回
    @Test
    @DisplayName("迁移：启动时把历史明文请求头加密写回")
    void legacyHeadersMigratedOnStartup() {
        // listAll 返回一条历史明文数据
        when(dao.listAll()).thenReturn(List.of(new UserApiConfigDao.Row(
                // 名称、方法、地址
                9L, 1L, "待迁移", "GET", "https://api.example.com/v1",
                // 明文密钥
                "[{\"name\":\"Authorization\",\"value\":\"plain-secret\",\"enabled\":true}]", "[]",
                // params、bodyType、body、分组、标签、超时、重试、enabled
                "none", "", "默认分组", "", 15000, 0, true,
                // 时间与 extra_json
                "2026-11-16 10:00", "2026-11-16 10:00", null)));
        // updateHeaders 影响 1 行
        when(dao.updateHeaders(eq(9L), anyString())).thenReturn(1);

        // 执行迁移
        service.encryptLegacyHeaders();

        // 捕获写回的 headers_json
        ArgumentCaptor<String> headers = ArgumentCaptor.forClass(String.class);
        // 验证 updateHeaders 被调用
        verify(dao).updateHeaders(eq(9L), headers.capture());
        // 迁移后是密文
        assertTrue(headers.getValue().contains("enc:v1:"));
        // 不再含明文
        assertFalse(headers.getValue().contains("plain-secret"));
    }

    // 把 id 塞进请求体，表示走更新分支
    private static Map<String, Object> withId(Map<String, Object> payload, long id) {
        // 写入 id
        payload.put("id", id);
        // 返回同一个 Map（便于链式调用）
        return payload;
    }
}
