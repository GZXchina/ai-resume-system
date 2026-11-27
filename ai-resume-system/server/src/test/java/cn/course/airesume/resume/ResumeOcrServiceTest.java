package cn.course.airesume.resume;

// 断言工具
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
// 参数匹配器 any / eq
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
// 创建替身
import static org.mockito.Mockito.mock;
// 验证调用
import static org.mockito.Mockito.verify;
// 设定返回值
import static org.mockito.Mockito.when;

// 被测服务依赖的 AI 客户端
import cn.course.airesume.analysis.AiClient;
// AI 配置（开关 / 密钥 / 视觉模型 / 页数 / DPI）
import cn.course.airesume.analysis.AiProperties;
// 业务异常
import cn.course.airesume.common.BizException;
// 用 JDK 自带 ImageIO 现场生成图片，避免依赖素材文件
import java.awt.image.BufferedImage;
// 内存字节流
import java.io.ByteArrayOutputStream;
// 图片编码工具
import javax.imageio.ImageIO;
// PDFBox 用于生成测试用 PDF
import org.apache.pdfbox.pdmodel.PDDocument;
// PDF 页面对象
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 扫描件识别（FR-RESUME-05）：开关/密钥判定、MIME 传递、页数截断提示、单页失败的容错。
 * 全部用 Mock 的 AiClient，不需要真实密钥与网关。
 */
// 扫描件识别测试：只用 Mock 的 AiClient，不需要真实密钥与网关
class ResumeOcrServiceTest {

    // 构造配置的辅助方法：统一指定 OCR 开关、地址、密钥、模型、页数与 DPI
    private AiProperties props(boolean enabled, String key) {
        // 新建配置对象
        AiProperties p = new AiProperties();
        // 显式打开 OCR 开关（默认关闭）
        p.setOcrEnabled(true);
        // 给一个合法地址
        p.setEndpoint("https://ai-gateway.example.com/v1");
        // 是否启用 AI 由调用方决定
        p.setEnabled(enabled);
        // 密钥由调用方决定，用于测「缺密钥」分支
        p.setApiKey(key);
        // 视觉模型名
        p.setOcrModel("test-vision-model");
        // 最多识别 3 页
        p.setOcrMaxPages(3);
        // 渲染 DPI 150
        p.setOcrDpi(150);
        return p;
    }

    // 现场生成一张 w×h 的纯色 PNG
    private byte[] png(int w, int h) throws Exception {
        // RGB 三通道图像
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        // 编码结果写入内存流
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        // 按 png 格式编码
        ImageIO.write(img, "png", bos);
        // 返回字节
        return bos.toByteArray();
    }

    // 现场生成指定页数的 PDF
    private byte[] pdf(int pages) throws Exception {
        // try-with-resources 保证文档关闭
        try (PDDocument doc = new PDDocument()) {
            // 逐页添加空白页
            for (int i = 0; i < pages; i++) doc.addPage(new PDPage());
            // 保存到内存流
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            // 写出 PDF
            doc.save(bos);
            // 返回字节
            return bos.toByteArray();
        }
    }

    // OCR 关闭时必须给出明确提示，不能静默失败
    @Test
    @DisplayName("OCR 关闭时给出明确提示，不静默失败")
    void disabledGivesExplicitMessage() {
        // 基础配置：启用 AI 且有密钥
        AiProperties p = props(true, "test-key");
        // 单独把 OCR 开关关掉
        p.setOcrEnabled(false);
        // 构造被测服务
        ResumeOcrService s = new ResumeOcrService(mock(AiClient.class), p);

        // 调用识别，期望抛业务异常
        BizException e = assertThrows(BizException.class, () -> s.recognizeImage(new byte[10], "image/png"));
        // 提示里明确说「已关闭」
        assertTrue(e.getMessage().contains("已关闭"), e.getMessage());
    }

    // 缺少密钥时提示需要视觉模型
    @Test
    @DisplayName("缺少密钥时提示需要视觉模型")
    void missingKeyGivesExplicitMessage() {
        // 密钥传空串
        ResumeOcrService s = new ResumeOcrService(mock(AiClient.class), props(true, ""));
        // 调用识别
        BizException e = assertThrows(BizException.class, () -> s.recognizeImage(new byte[10], "image/png"));
        // 提示里含「视觉模型」，告知用户需要配什么
        assertTrue(e.getMessage().contains("视觉模型"), e.getMessage());
    }

    // 图片按传入的 MIME 调用模型
    @Test
    @DisplayName("图片按传入的 MIME 调用模型")
    void passesImageMime() throws Exception {
        // AiClient 替身
        AiClient ai = mock(AiClient.class);
        // 只有 MIME 与模型名都对上才返回文本
        when(ai.ocrImage(any(), eq("image/png"), eq("test-vision-model"))).thenReturn("张伟 13800138000");
        // 构造被测服务
        ResumeOcrService s = new ResumeOcrService(ai, props(true, "test-key"));

        // 识别一张 20×20 的 PNG
        ResumeOcrService.OcrResult r = s.recognizeImage(png(20, 20), "image/png");

        // 模型返回的文本被原样带回
        assertEquals("张伟 13800138000", r.text());
        // 验证调用参数：MIME 与模型名都正确
        verify(ai).ocrImage(any(), eq("image/png"), eq("test-vision-model"));
    }

    // 模型返回空白文本要报错
    @Test
    @DisplayName("模型返回空白文本时提示未识别到文字")
    void blankTextIsRejected() throws Exception {
        // AiClient 替身
        AiClient ai = mock(AiClient.class);
        // 固定返回三个空格
        when(ai.ocrImage(any(), any(), any())).thenReturn("   ");
        // 构造被测服务
        ResumeOcrService s = new ResumeOcrService(ai, props(true, "test-key"));

        // 调用识别
        BizException e = assertThrows(BizException.class, () -> s.recognizeImage(png(20, 20), "image/png"));
        // 提示「未识别到文字」，引导用户换更清晰的图片
        assertTrue(e.getMessage().contains("未识别到文字"), e.getMessage());
    }

    // 扫描件超出页数上限时要给截断提示
    @Test
    @DisplayName("扫描件超出页数上限时给出截断提示")
    void pdfTruncationIsReported() throws Exception {
        // AiClient 替身
        AiClient ai = mock(AiClient.class);
        // 每页都返回同一段文本
        when(ai.ocrImage(any(), any(), any())).thenReturn("第 N 页内容");
        // 构造被测服务（最多 3 页）
        ResumeOcrService s = new ResumeOcrService(ai, props(true, "test-key"));

        // 识别一个 5 页的 PDF
        ResumeOcrService.OcrResult r = s.recognizePdf(pdf(5));

        // 提示里说明总页数 5
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("共 5 页")), r.notes().toString());
        // 提示里说明只处理了前 3 页
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("前 3 页")), r.notes().toString());
    }

    // 单页失败不影响其余页
    @Test
    @DisplayName("单页识别失败不影响其余页，并标注失败页号")
    void pdfPartialFailureKeepsOtherPages() throws Exception {
        // AiClient 替身
        AiClient ai = mock(AiClient.class);
        // 第一次调用抛异常
        when(ai.ocrImage(any(), any(), any()))
                // 模拟网关 502
                .thenThrow(new AiClient.AiException("模拟网关 502"))
                // 第二次调用返回正文
                .thenReturn("第二页正文");
        // 构造被测服务
        ResumeOcrService s = new ResumeOcrService(ai, props(true, "test-key"));

        // 识别 2 页 PDF：第 1 页失败、第 2 页成功
        ResumeOcrService.OcrResult r = s.recognizePdf(pdf(2));

        // 结果里保留第 2 页文本
        assertEquals("第二页正文", r.text());
        // 提示里标注第 1 页失败及页号
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("第 1 页")), r.notes().toString());
    }

    // 所有页都失败时要抛可读错误
    @Test
    @DisplayName("所有页都失败时抛出可读错误，而不是返回空草稿")
    void pdfAllPagesFailed() throws Exception {
        // AiClient 替身，每次调用都抛异常
        AiClient ai = mock(AiClient.class);
        // 模拟网关不可用
        when(ai.ocrImage(any(), any(), any())).thenThrow(new AiClient.AiException("模拟网关不可用"));
        // 构造被测服务
        ResumeOcrService s = new ResumeOcrService(ai, props(true, "test-key"));

        // 识别 2 页 PDF
        BizException e = assertThrows(BizException.class, () -> s.recognizePdf(pdf(2)));
        // 错误信息说明「扫描件识别失败」，而不是返回空草稿
        assertTrue(e.getMessage().contains("扫描件识别失败"), e.getMessage());
    }

    // DPI 与页数配置越界要被钳制
    @Test
    @DisplayName("DPI 与页数配置越界时被钳制，不会放大到不可控范围")
    void configIsClamped() throws Exception {
        // AiClient 替身
        AiClient ai = mock(AiClient.class);
        // 始终返回文本
        when(ai.ocrImage(any(), any(), any())).thenReturn("文本");
        // 基础配置
        AiProperties p = props(true, "test-key");
        // 把 DPI 设成 5000（远超合理值）
        p.setOcrDpi(5000);
        // 把页数设成 500
        p.setOcrMaxPages(500);
        // 构造被测服务
        ResumeOcrService s = new ResumeOcrService(ai, p);

        // 不抛异常即说明 5000 DPI / 500 页被钳制到安全范围
        // 识别 1 页 PDF：不抛异常、不 OOM 即说明钳制生效
        ResumeOcrService.OcrResult r = s.recognizePdf(pdf(1));
        // 文本原样返回
        assertEquals("文本", r.text());
    }
}
