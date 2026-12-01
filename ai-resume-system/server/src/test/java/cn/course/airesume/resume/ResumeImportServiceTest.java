package cn.course.airesume.resume;

// 断言工具
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
// Mockito 参数匹配器：any() 任意值、eq() 精确匹配
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
// mock：创建替身对象
import static org.mockito.Mockito.mock;
// never：验证某方法从未被调用
import static org.mockito.Mockito.never;
// verify：验证调用确实发生
import static org.mockito.Mockito.verify;
// when：设定替身返回值
import static org.mockito.Mockito.when;

// 业务异常
import cn.course.airesume.common.BizException;
// UTF-8 常量，构造文件字节用
import java.nio.charset.StandardCharsets;
// 技能与提示都是 List
import java.util.List;
// 解析结果用 Map 承载
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
// Spring 提供的内存版 MultipartFile，无需真实 HTTP 请求
import org.springframework.mock.web.MockMultipartFile;

/**
 * 简历导入的文本抽取与启发式识别（FR-RESUME-04/05）。
 * 不依赖 Spring 容器与数据库，OCR 服务用 Mock 替身。
 */
// 导入服务测试：只测文本抽取与启发式识别，OCR 用 Mock 替身
class ResumeImportServiceTest {

    // 样例简历文本：姓名/意向/电话邮箱/技能/项目各占一行，覆盖各类启发式规则
    private static final String SAMPLE = """
            张伟
            求职意向：Java 后端开发实习生
            电话：13800138000 邮箱：zhangwei@example.com
            技能：Java、Spring Boot、MySQL
            项目经历
            校园二手交易平台
            2024.03-2024.06 负责后端接口开发与数据库设计。
            """;

    // 构造被测服务的辅助方法：只需注入 OCR 替身
    private ResumeImportService service(ResumeOcrService ocr) {
        // 其余依赖由服务内部默认值处理
        return new ResumeImportService(ocr);
    }

    // 构造 TXT 上传文件（字段名固定为 file）
    private MockMultipartFile txt(String name, String content) {
        // 内容按 UTF-8 编码，与浏览器上传一致
        return new MockMultipartFile("file", name, "text/plain", content.getBytes(StandardCharsets.UTF_8));
    }

    // TXT 导入：核心字段识别
    @Test
    @DisplayName("TXT 导入：识别姓名、求职意向、电话、邮箱与技能")
    // 关闭 Map 泛型强制转换的未检查警告
    @SuppressWarnings("unchecked")
    // 解析样例文本
    void parseTxtExtractsCoreFields() {
        // OCR 传替身：TXT 路径不应触发 OCR
        Map<String, Object> d = service(mock(ResumeOcrService.class)).parse(txt("简历.txt", SAMPLE));

        // 姓名取首行
        assertEquals("张伟", d.get("personName"));
        // 求职意向按「求职意向：」标签提取
        assertEquals("Java 后端开发实习生", d.get("target"));
        // 手机号按标签提取
        assertEquals("13800138000", d.get("phone"));
        // 邮箱按标签提取
        assertEquals("zhangwei@example.com", d.get("email"));
        // 技能列表从「技能：」行切分而来
        List<String> skills = (List<String>) d.get("skills");
        // 应识别 Java
        assertTrue(skills.contains("Java"), "应识别 Java: " + skills);
        // 应识别 Spring Boot
        assertTrue(skills.contains("Spring Boot"), "应识别 Spring Boot: " + skills);
        // 应识别 MySQL
        assertTrue(skills.contains("MySQL"), "应识别 MySQL: " + skills);
        // 项目经历非空即算识别成功
        assertFalse(((List<Map<String, String>>) d.get("projects")).isEmpty(), "应识别到项目经历");
    }

    // UTF-8 BOM 处理：记事本保存的文件常带 BOM
    @Test
    @DisplayName("TXT 导入：剥离 UTF-8 BOM，避免姓名带不可见字符")
    void stripsUtf8Bom() {
        // 在样例前拼接 \uFEFF 模拟带 BOM 的文件
        Map<String, Object> d = service(mock(ResumeOcrService.class))
                // 上传带 BOM 的 TXT
                .parse(txt("bom.txt", "\uFEFF" + SAMPLE));

        // 姓名不应带不可见字符
        assertEquals("张伟", d.get("personName"));
    }

    // 导入结果始终要带草稿提示
    @Test
    @DisplayName("导入结果始终带草稿提示")
    // 关闭警告
    @SuppressWarnings("unchecked")
    void alwaysWarnsDraft() {
        // 解析样例
        Map<String, Object> d = service(mock(ResumeOcrService.class)).parse(txt("简历.txt", SAMPLE));
        // 取提示列表
        List<String> warnings = (List<String>) d.get("warnings");
        // 至少一条提示含「草稿」，提醒用户核对识别结果
        assertTrue(warnings.stream().anyMatch(w -> w.contains("草稿")), warnings.toString());
    }

    // 扩展名不在白名单时拒绝
    @Test
    @DisplayName("不支持的扩展名被拒绝")
    void rejectsUnsupportedExtension() {
        // 构造 .exe 文件
        MockMultipartFile f = new MockMultipartFile("file", "a.exe", "application/octet-stream", new byte[32]);
        // 应抛业务异常
        BizException e = assertThrows(BizException.class, () -> service(mock(ResumeOcrService.class)).parse(f));
        // 提示里含「格式」，告知用户支持哪些格式
        assertTrue(e.getMessage().contains("格式"), e.getMessage());
    }

    // 大小上限 5MB
    @Test
    @DisplayName("超过 5MB 的文件被拒绝")
    void rejectsOversizeFile() {
        // 刚好 5MB + 1 字节，越界
        byte[] big = new byte[5 * 1024 * 1024 + 1];
        // 构造超限文件
        MockMultipartFile f = new MockMultipartFile("file", "big.txt", "text/plain", big);
        // 应被拒绝
        BizException e = assertThrows(BizException.class, () -> service(mock(ResumeOcrService.class)).parse(f));
        // 提示里给出具体上限 5MB
        assertTrue(e.getMessage().contains("5MB"), e.getMessage());
    }

    // 伪造文件头：扩展名是 png 但内容不是
    @Test
    @DisplayName("伪造 PNG 文件头被拒绝，且不会调用 OCR")
    void rejectsFakePngWithoutCallingOcr() {
        // OCR 替身，用于验证「根本没被调用」
        ResumeOcrService ocr = mock(ResumeOcrService.class);
        // 64 字节伪造内容
        byte[] fake = new byte[64];
        // 首字节正确（PNG 魔数 0x89）
        fake[0] = (byte) 0x89;
        // 第二字节错误，整体不构成 PNG
        fake[1] = 'A';
        // 文件名与 MIME 都伪装成 PNG
        MockMultipartFile f = new MockMultipartFile("file", "fake.png", "image/png", fake);

        // 应被拒绝
        assertThrows(BizException.class, () -> service(ocr).parse(f));
        // 关键断言：校验失败时不能调用 OCR，避免白花一次模型调用
        verify(ocr, never()).recognizeImage(any(), any());
    }

    // JPG 的 MIME 必须按 image/jpeg 传递
    @Test
    @DisplayName("JPG 图片按 image/jpeg 传给 OCR，不再误报为 PNG")
    void passesJpegMimeToOcr() {
        // OCR 替身
        ResumeOcrService ocr = mock(ResumeOcrService.class);
        // 设定：只有 MIME 为 image/jpeg 时才返回结果
        when(ocr.recognizeImage(any(), eq("image/jpeg")))
                // 返回样例文本，无附加提示
                .thenReturn(new ResumeOcrService.OcrResult(SAMPLE, List.of(), 1));

        // JPG 魔数：FF D8 FF E0
        byte[] jpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 0, 0, 0, 0, 0};
        // 文件名 .jpg、MIME image/jpeg
        MockMultipartFile f = new MockMultipartFile("file", "photo.jpg", "image/jpeg", jpeg);
        // 解析
        Map<String, Object> d = service(ocr).parse(f);

        // 验证传给 OCR 的 MIME 是 image/jpeg
        verify(ocr).recognizeImage(any(), eq("image/jpeg"));
        // 姓名来自 OCR 返回的文本
        assertEquals("张伟", d.get("personName"));
    }

    // PNG 的 MIME 为 image/png
    @Test
    @DisplayName("PNG 的 MIME 为 image/png")
    void passesPngMimeToOcr() {
        // OCR 替身
        ResumeOcrService ocr = mock(ResumeOcrService.class);
        // 只有 MIME 为 image/png 时返回
        when(ocr.recognizeImage(any(), eq("image/png")))
                // 返回样例文本 + 一条附加提示
                .thenReturn(new ResumeOcrService.OcrResult(SAMPLE, List.of("附加提示"), 1));

        // PNG 魔数：89 50 4E 47 0D 0A 1A 0A
        byte[] png = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0};
        // 文件名 .png、MIME image/png
        MockMultipartFile f = new MockMultipartFile("file", "photo.png", "image/png", png);
        // 关闭警告
        @SuppressWarnings("unchecked")
        // 解析
        Map<String, Object> d = service(ocr).parse(f);

        // 验证 MIME 正确
        verify(ocr).recognizeImage(any(), eq("image/png"));
        // 关闭警告
        @SuppressWarnings("unchecked")
        // 取提示列表
        List<String> warnings = (List<String>) d.get("warnings");
        // OCR 附加提示应合并进 warnings，前端要能看到
        assertTrue(warnings.contains("附加提示"), "OCR 附加提示应合并进 warnings: " + warnings);
    }

    // 图片导入的来源说明：engine=ocr、used=true、pages=1
    @Test
    @DisplayName("图片导入返回文字来源说明：ocr / used / 1 页")
    @SuppressWarnings("unchecked")
    void imageImportReportsOcrMeta() {
        // OCR 替身：可用，返回样例文本
        ResumeOcrService ocr = mock(ResumeOcrService.class);
        when(ocr.isAvailable()).thenReturn(true); // 标记可用
        when(ocr.modelName()).thenReturn("test-vision-model"); // 模型名
        when(ocr.recognizeImage(any(), eq("image/png")))
                .thenReturn(new ResumeOcrService.OcrResult(SAMPLE, List.of(), 1)); // 识别 1 页
        // PNG 魔数
        byte[] png = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0};
        MockMultipartFile f = new MockMultipartFile("file", "photo.png", "image/png", png);
        // 走普通导入入口
        Map<String, Object> d = service(ocr).parse(f);
        // 取来源说明
        Map<String, Object> meta = (Map<String, Object>) d.get("ocr");
        // 图片必然来自 OCR
        assertEquals("ocr", meta.get("engine"));
        // used 为 true
        assertEquals(Boolean.TRUE, meta.get("used"));
        // 单张图片 1 页
        assertEquals(1, meta.get("pages"));
        // 模型名原样返回，供前端展示
        assertEquals("test-vision-model", meta.get("model"));
        // 普通入口 requested 应为 false
        assertEquals(Boolean.FALSE, meta.get("requested"));
    }

    // OCR 入口对 Word/文本文件直接拒绝，提示改用普通导入
    @Test
    @DisplayName("OCR 入口拒绝 TXT：提示改用从文件导入")
    void ocrEntryRejectsTextFile() {
        // OCR 替身
        ResumeOcrService ocr = mock(ResumeOcrService.class);
        // 以 ocr=true 解析 TXT 应抛业务异常
        BizException e = assertThrows(BizException.class, () -> service(ocr).parse(txt("简历.txt", SAMPLE), true));
        // 提示要点明 OCR 与替代入口
        assertTrue(e.getMessage().contains("OCR") && e.getMessage().contains("从文件导入"), e.getMessage());
        // 不应调用 OCR
        verify(ocr, never()).recognizePdf(any());
    }

    // 普通 TXT 导入的来源说明：本地解码，engine=txt 且未调用 OCR
    @Test
    @DisplayName("普通 TXT 导入返回来源说明：engine=txt 且未调用 OCR")
    @SuppressWarnings("unchecked")
    void txtImportReportsLocalEngine() {
        // 解析 TXT
        Map<String, Object> d = service(mock(ResumeOcrService.class)).parse(txt("简历.txt", SAMPLE));
        // 取来源说明
        Map<String, Object> meta = (Map<String, Object>) d.get("ocr");
        // 本地解码
        assertEquals("txt", meta.get("engine"));
        // 未调用 OCR
        assertEquals(Boolean.FALSE, meta.get("used"));
        // 非识别时模型名为空
        assertTrue(meta.get("model") == null);
    }

    // OCR 能力状态：只返回开关、模型、页数与原因，不含密钥
    @Test
    @DisplayName("OCR 状态接口返回可用性与原因")
    void ocrStatusReportsAvailability() {
        // OCR 不可用的替身
        ResumeOcrService ocr = mock(ResumeOcrService.class);
        when(ocr.isAvailable()).thenReturn(false); // 不可用
        when(ocr.isEnabled()).thenReturn(true); // 开关打开
        when(ocr.unavailableMessage()).thenReturn("扫描件识别需要视觉模型"); // 原因
        // 取状态
        Map<String, Object> s = service(ocr).ocrStatus();
        // 不可用
        assertEquals(Boolean.FALSE, s.get("available"));
        // 开关状态原样返回
        assertEquals(Boolean.TRUE, s.get("enabled"));
        // 原因透传
        assertEquals("扫描件识别需要视觉模型", s.get("message"));
        // 不应出现密钥字段
        assertTrue(!s.containsKey("apiKey") && !s.containsKey("endpoint"));
    }
}
