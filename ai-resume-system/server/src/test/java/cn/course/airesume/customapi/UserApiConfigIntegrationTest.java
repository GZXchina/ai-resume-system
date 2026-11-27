package cn.course.airesume.customapi;

// 断言工具
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// ThreadLocal 登录上下文
import cn.course.airesume.auth.AuthContext;
// 登录用户模型
import cn.course.airesume.auth.LoginUser;
// 业务异常
import cn.course.airesume.common.BizException;
// Jackson 对象映射
import com.fasterxml.jackson.databind.ObjectMapper;
// JDK HttpServer 的请求/响应对象
import com.sun.net.httpserver.HttpExchange;
// JDK 自带 HTTP 服务，充当被调用的目标接口
import com.sun.net.httpserver.HttpServer;
// IO 与网络、字符集
import java.io.IOException;
import java.io.OutputStream;
// 绑定地址，端口 0 自动分配
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
// 有序 Map / List / Map
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
// 生命周期与用例排序
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
// MethodOrderer 配合 @Order
import org.junit.jupiter.api.MethodOrderer;
// @Order 指定执行序号
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
// PER_CLASS 生命周期
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
// Spring 依赖注入
import org.springframework.beans.factory.annotation.Autowired;
// 启动完整 Spring 上下文
import org.springframework.boot.test.context.SpringBootTest;
// JdbcTemplate 直接操作数据库
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 自定义 API 集成测试（v2.0）：真实 Spring 上下文 + MySQL + 本机 HttpServer，
 * 覆盖配置增删改查、分组/标签过滤、复制、归属隔离、真实调用与异常校验。
 *
 * <p>测试数据统一以 {@code IT-API-} 开头，开始与结束各清理一次，不影响演示数据。
 */
// @SpringBootTest：真实 Spring 上下文 + MySQL + 本机 HttpServer
@SpringBootTest
// PER_CLASS：@BeforeAll 可用实例方法
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
// 按 @Order 顺序执行：后面的用例依赖前面创建的配置
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
// 自定义 API 集成测试：增删改查、过滤、复制、归属隔离与真实调用
class UserApiConfigIntegrationTest {

    // 测试数据统一前缀，便于开始与结束时精确清理
    private static final String PREFIX = "IT-API-";
    // 静态复用 ObjectMapper
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // 注入被测服务
    @Autowired
    // 被测服务
    private UserApiConfigService service;
    // 注入 DAO（断言落库结果）
    @Autowired
    // 注入 DAO
    private UserApiConfigDao dao;
    // 注入 JdbcTemplate（直接查库验证加密）
    @Autowired
    // 注入 JdbcTemplate
    private JdbcTemplate jdbc;

    // 目标服务实例
    private HttpServer server;
    // 服务实际监听端口
    private int port;
    // 主测试用户 id（第一个学生）
    private long userId;
    // 另一个学生 id（验证归属隔离）
    private long otherUserId;
    // 用例 1 创建的配置 id，后续用例复用
    private String createdId;

    // @BeforeAll：准备用户、清理残留数据、启动目标服务
    @BeforeAll
    void setUp() throws Exception {
        // 取第一个学生的 id，作为主测试用户
        userId = jdbc.queryForObject(
                // 按角色与排序取 id，结果可预期
                "SELECT id FROM sys_user WHERE role='STUDENT' ORDER BY id LIMIT 1", Long.class);
        // 取另一个学生的 id
        otherUserId = jdbc.queryForObject(
                // 排除主测试用户
                "SELECT id FROM sys_user WHERE role='STUDENT' AND id<>? ORDER BY id LIMIT 1",
                // 传入 id 作为参数占位
                Long.class, userId);
        // 先清理上次运行可能残留的数据
        cleanupData();

        // 绑定回环地址、端口自动分配
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // /echo：回显方法、查询串、鉴权头与请求体
        server.createContext("/echo", exchange -> {
            // 有序 Map 保证回显字段顺序
            Map<String, Object> payload = new LinkedHashMap<>();
            // 请求方法
            payload.put("method", exchange.getRequestMethod());
            // 原始查询串
            payload.put("query", exchange.getRequestURI().getRawQuery());
            // Authorization 头（验证敏感头是否真的发出）
            payload.put("authorization", exchange.getRequestHeaders().getFirst("Authorization"));
            // 请求体按 UTF-8 读出
            payload.put("body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            // 序列化为 JSON 字节
            byte[] bytes = MAPPER.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8);
            // 设置内容类型
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            // 发送状态行与长度
            exchange.sendResponseHeaders(200, bytes.length);
            // try-with-resources 关闭响应流
            try (OutputStream out = exchange.getResponseBody()) {
                // 写出正文
                out.write(bytes);
            }
        });
        // 启动服务
        server.start();
        // 取实际端口
        port = server.getAddress().getPort();
    }

    // @AfterAll：清理数据并停止服务
    @AfterAll
    void tearDown() {
        // 再清一次，避免测试数据污染演示库
        cleanupData();
        // stop(0)：不等待现有请求
        if (server != null) server.stop(0);
    }

    // @BeforeEach：模拟已登录的主测试用户
    @BeforeEach
    void login() {
        // 把登录用户放入 ThreadLocal，服务层据此取 userId
        AuthContext.set(new LoginUser(userId, "it-student", "集成测试学生", "STUDENT", "ACTIVE"));
    }

    // @AfterEach：清理登录上下文
    @AfterEach
    void logout() {
        // 清空当前用户
        AuthContext.clear();
    }

    // 按前缀删除测试配置
    private void cleanupData() {
        // LIKE 前缀匹配，只删测试数据
        jdbc.update("DELETE FROM user_api_config WHERE name LIKE 'IT-API-%'");
    }

    // 构造一份合法的配置请求体
    private Map<String, Object> payload(String name, String url) {
        // 有序 Map 承载字段
        Map<String, Object> m = new LinkedHashMap<>();
        // 配置名称
        m.put("name", name);
        // 使用 POST（配合下面的 JSON 请求体）
        m.put("method", "POST");
        // 目标地址
        m.put("url", url);
        // 分组名
        m.put("group", "IT-测试组");
        // 标签串（逗号分隔，服务端会拆成数组）
        m.put("tags", "集成测试,接口");
        // 一个普通请求头
        m.put("headers", List.of(Map.of("name", "X-Trace", "value", "it-001")));
        // 一个 number 类型参数，带默认值
        m.put("params", List.of(Map.of("name", "page", "type", "number", "defaultValue", "2")));
        // 请求体类型为 json
        m.put("bodyType", "json");
        // 请求体内容含中文，验证编码
        m.put("body", "{\"hello\":\"世界\"}");
        // 超时 5 秒
        m.put("timeoutMs", 5000);
        // 不重试
        m.put("retries", 0);
        return m;
    }

    // 拼出目标服务的 /echo 地址
    private String echoUrl() {
        // 端口取服务实际监听值
        return "http://127.0.0.1:" + port + "/echo";
    }

    // 用例 1：创建
    @Test
    // 第一个执行，后续用例复用其 id
    @Order(1)
    @DisplayName("创建：配置落库并返回完整结构")
    // 保存配置
    void createConfig() {
        // 提交名称与地址
        Map<String, Object> out = service.save(payload(PREFIX + "甲", echoUrl()));

        // 记录 id，供后续用例使用
        createdId = String.valueOf(out.get("id"));
        // 必须返回 id
        assertNotNull(createdId);
        // 名称按提交值保存
        assertEquals(PREFIX + "甲", out.get("name"));
        // 方法为 POST
        assertEquals("POST", out.get("method"));
        // 分组按提交值保存
        assertEquals("IT-测试组", out.get("group"));
        // 标签串被拆成数组
        assertEquals(List.of("集成测试", "接口"), out.get("tags"));
        // 请求头 1 条
        assertEquals(1, ((List<?>) out.get("headers")).size());
        // 参数 1 条
        assertEquals(1, ((List<?>) out.get("params")).size());
        // DAO 能按 id 查到记录
        assertTrue(dao.findById(Long.parseLong(createdId)).isPresent());
        // 直接查库看请求头字段的原始文本
        String stored = jdbc.queryForObject(
                // 只取 headers_json 一列
                "SELECT headers_json FROM user_api_config WHERE id=?", String.class,
                // 按 id 查
                Long.parseLong(createdId));
        // 请求头值应以密文形式落库
        assertTrue(stored.contains("enc:v1:"), "请求头值应加密落库");
        // 明文不得写入数据库
        assertFalse(stored.contains("it-001"), "明文不得写入数据库");
    }

    // 用例 10：敏感头加密与解密发送
    @Test
    // 第十个执行（排在最后，因为会删除自己创建的配置）
    @Order(10)
    @DisplayName("加密：Authorization 密文落库、回显掩码、调用时解密发送")
    // 构造带 Authorization 的请求体
    void sensitiveHeaderEncrypted() {
        // 基于标准请求体改造
        Map<String, Object> p = payload(PREFIX + "加密", echoUrl());
        // 敏感头带 Bearer 前缀的密钥
        p.put("headers", List.of(Map.of("name", "Authorization", "value", "Bearer it-secret-9999")));
        // 保存
        Map<String, Object> out = service.save(p);
        // 取 id
        long id = Long.parseLong(String.valueOf(out.get("id")));

        // 查库看落库的请求头
        String stored = jdbc.queryForObject(
                // 只取该列
                "SELECT headers_json FROM user_api_config WHERE id=?", String.class, id);
        // 应是密文
        assertTrue(stored.contains("enc:v1:"));
        // 库里不能有明文密钥
        assertFalse(stored.contains("it-secret-9999"));

        // 关闭泛型转换警告
        @SuppressWarnings("unchecked")
        // 取返回给前端的请求头列表
        List<Map<String, Object>> headers = (List<Map<String, Object>>) out.get("headers");
        // 敏感头标记 masked=true
        assertEquals(true, headers.get(0).get("masked"));
        // 回显值已掩码：首 4 位 + **** + 末 4 位
        assertEquals("Bear****9999", headers.get(0).get("value"));

        // 调用该配置（服务端代发真实请求）
        Map<String, Object> result = service.invoke(id, Map.of());
        // 目标收到的 Authorization 应是解密后的明文
        assertTrue(String.valueOf(result.get("body")).contains("Bearer it-secret-9999"),
                // 说明调用时会解密再发送
                "调用时应解密并真实发送");
        // 用完即删，避免影响后续用例与演示数据
        service.remove(id);
    }

    // 用例 2：过滤查询
    @Test
    // 第二个执行（用例 1 的数据已存在）
    @Order(2)
    @DisplayName("查询：关键字、分组、标签过滤均命中同一条配置")
    // 不带任何过滤条件查全部
    void listWithFilters() {
        // list(关键字, 分组, 标签) 三个参数
        Map<String, Object> all = service.list(null, null, null);
        // 应能查到用例 1 创建的配置
        assertTrue(containsName(all, PREFIX + "甲"));

        // 按关键字过滤
        assertTrue(containsName(service.list("甲", null, null), PREFIX + "甲"));
        // 按分组过滤
        assertTrue(containsName(service.list(null, "IT-测试组", null), PREFIX + "甲"));
        // 按标签过滤
        assertTrue(containsName(service.list(null, null, "集成测试"), PREFIX + "甲"));
        // 不存在的分组应查不到
        assertFalse(containsName(service.list(null, "不存在的分组", null), PREFIX + "甲"));

        // 返回的分组清单里包含该分组（供侧栏渲染）
        assertTrue(((List<?>) all.get("groups")).contains("IT-测试组"));
        // 返回的标签清单里包含该标签
        assertTrue(((List<?>) all.get("tags")).contains("集成测试"));
    }

    // 判断结果列表里是否包含指定名称的配置
    private boolean containsName(Map<String, Object> result, String name) {
        // 取 items 数组
        List<?> items = (List<?>) result.get("items");
        // 任意一项名称匹配即返回 true
        return items.stream().anyMatch(it -> name.equals(((Map<?, ?>) it).get("name")));
    }

    // 用例 3：更新
    @Test
    // 第三个执行
    @Order(3)
    @DisplayName("更新：修改名称、方法与分组后重新读取生效")
    // 构造修改后的请求体
    void updateConfig() {
        // 名称改成「乙」
        Map<String, Object> p = payload(PREFIX + "乙", echoUrl());
        // 带上用例 1 的 id，表示更新而非新建
        p.put("id", createdId);
        // 方法改为 PUT
        p.put("method", "PUT");
        // 分组改名
        p.put("group", "IT-修改后");
        // 保存
        Map<String, Object> out = service.save(p);

        // 名称已更新
        assertEquals(PREFIX + "乙", out.get("name"));
        // 方法已更新
        assertEquals("PUT", out.get("method"));
        // 分组已更新
        assertEquals("IT-修改后", out.get("group"));
        // id 保持不变，说明走的是更新分支
        assertEquals(createdId, String.valueOf(out.get("id")));
    }

    // 用例 4：复制
    @Test
    // 第四个执行
    @Order(4)
    @DisplayName("复制：自动生成「副本」名称，源配置保持不变")
    // 复制用例 1/3 的那条配置
    void duplicateConfig() {
        // 调用复制接口
        Map<String, Object> copy = service.duplicate(Long.parseLong(createdId));
        // 取副本名称
        String copyName = String.valueOf(copy.get("name"));
        // 副本名称以原名开头
        assertTrue(copyName.startsWith(PREFIX + "乙"));
        // 并以「副本」结尾
        assertTrue(copyName.endsWith("副本"));
        // 副本是新 id
        assertFalse(createdId.equals(String.valueOf(copy.get("id"))));

        // 源配置名称未被改动
        assertEquals(PREFIX + "乙", service.get(Long.parseLong(createdId)).get("name"));
    }

    // 用例 5：归属隔离
    @Test
    // 第五个执行
    @Order(5)
    @DisplayName("归属：其他学生不可读取或调用该配置")
    // 临时切换成另一个学生
    void ownershipIsolated() {
        // try/finally 保证切回主测试用户
        try {
            // 登录为另一个学生
            AuthContext.set(new LoginUser(otherUserId, "it-other", "其他学生", "STUDENT", "ACTIVE"));
            // 读他人配置应被拒绝
            assertThrows(BizException.class, () -> service.get(Long.parseLong(createdId)));
            // 调用他人配置也应被拒绝
            assertThrows(BizException.class, () -> service.invoke(Long.parseLong(createdId), Map.of()));
            // 列表中看不到他人的配置
            assertFalse(containsName(service.list(null, null, null), PREFIX + "乙"));
        // finally 块
        } finally {
            // 切回主测试用户，避免影响后续用例
            AuthContext.set(new LoginUser(userId, "it-student", "集成测试学生", "STUDENT", "ACTIVE"));
        }
    }

    // 用例 6：调用已保存配置
    @Test
    // 第六个执行
    @Order(6)
    @DisplayName("调用：服务端代发真实请求，返回状态码、耗时与响应内容")
    // 调用用例 3 更新后的配置（方法为 PUT）
    void invokeSavedConfig() {
        // invoke(id, 覆盖参数)
        Map<String, Object> result = service.invoke(Long.parseLong(createdId), Map.of());

        // 调用成功
        assertEquals(true, result.get("ok"));
        // 状态码 200
        assertEquals(200, result.get("status"));
        // 只尝试 1 次（retries=0）
        assertEquals(1, result.get("attempts"));
        // 返回耗时
        assertNotNull(result.get("durationMs"));
        // URL 里带上默认值 page=2
        assertTrue(String.valueOf(result.get("url")).contains("page=2"));
        // 回显体里能看到中文请求体
        assertTrue(String.valueOf(result.get("body")).contains("世界"));
        // 回显体里能看到方法为 PUT
        assertTrue(String.valueOf(result.get("body")).contains("PUT"));
    }

    // 用例 7：草稿测试不落库
    @Test
    // 第七个执行
    @Order(7)
    @DisplayName("测试：未保存的草稿也能直接发请求，且不会写入数据库")
    // 草稿名称
    void testDraftWithoutPersisting() {
        // 用未保存的配置直接发请求
        String draftName = PREFIX + "草稿";
        // test 接口不写入数据库
        Map<String, Object> result = service.test(payload(draftName, echoUrl()));

        // 调用成功
        assertEquals(true, result.get("ok"));
        // 状态码 200
        assertEquals(200, result.get("status"));
        // 按名称统计结果为 0，证明没有落库
        assertEquals(0, dao.countByName(userId, draftName));
    }

    // 用例 8：异常入参
    @Test
    // 第八个执行
    @Order(8)
    @DisplayName("异常：非法地址、非法参数类型、同名配置均被拒绝")
    // 缺少协议头的地址应被拒绝
    void invalidPayloadsRejected() {
        // 地址写成 api.example.com
        assertThrows(BizException.class, () -> service.save(payload(PREFIX + "坏地址", "api.example.com")));

        // number 类型参数给了非数字值
        Map<String, Object> badParam = payload(PREFIX + "坏参数", echoUrl());
        // value=abc 不是数字
        badParam.put("params", List.of(Map.of("name", "page", "type", "number", "value", "abc")));
        // 应被拒绝
        assertThrows(BizException.class, () -> service.save(badParam));

        // 名称与已有配置重复，应被拒绝
        assertThrows(BizException.class, () -> service.save(payload(PREFIX + "乙", echoUrl())));
    }

    // 用例 9：删除
    @Test
    // 第九个执行
    @Order(9)
    @DisplayName("删除：删除后详情不可读，列表不再包含")
    void deleteConfig() {
        // 删除用例 3 的那条配置
        service.remove(Long.parseLong(createdId));
        // 删除后详情不可读
        assertThrows(BizException.class, () -> service.get(Long.parseLong(createdId)));
        // 列表中也不再包含它
        assertFalse(containsName(service.list(null, null, null), PREFIX + "乙"));
    }
}
