package cn.course.airesume.resume;

import cn.course.airesume.analysis.AiClient;
import cn.course.airesume.analysis.AiProperties;
import cn.course.airesume.common.BizException;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 扫描件识别（FR-RESUME-05）：把无文字层的 PDF / 图片简历交给多模态模型做 OCR。
 *
 * <p>实现选择：不引入本地 Tesseract（需额外安装与中文语言包），
 * 复用已接入的 OpenAI 兼容网关，用支持图片输入的模型识别中文。
 *
 * <p>健壮性约定：
 * <ul>
 *   <li>图片先按最长边与体积归一化，PNG 超限自动转 JPEG，再超限才降采样，降采样会给出提示；</li>
 *   <li>扫描件逐页识别，单页失败不丢弃已成功的页，只标注失败页号；</li>
 *   <li>页数上限、DPI 均做上下限钳制，避免配置错误导致内存溢出或超长耗时；</li>
 *   <li>附加说明通过 {@link OcrResult#notes()} 返回，由导入服务合并进 warnings。</li>
 * </ul>
 */
@Service // 扫描件识别服务，依赖多模态模型可用性
public class ResumeOcrService {
    private static final Logger log = LoggerFactory.getLogger(ResumeOcrService.class); // 记录单页失败与整体失败原因

    /** 单页图片上限，避免 base64 后请求体过大被网关拒绝 */
    private static final long MAX_PAGE_BYTES = 3L * 1024 * 1024;
    /** 单边像素上限，兼顾清晰度与请求体积 */
    private static final int MAX_EDGE_PX = 2400;
    /** DPI 钳制区间：过低无法识别，过高易 OOM */
    private static final int MIN_DPI = 96;
    private static final int MAX_DPI = 300;
    /** 页数硬上限，防止配置成 100 页时长时间占用线程 */
    private static final int MAX_PAGES_CAP = 20;
    /** JPEG 压缩质量 */
    private static final float JPEG_QUALITY = 0.9f;

    private final AiClient aiClient; // 负责实际调用多模态模型
    private final AiProperties props; // 读取 OCR 开关、模型名、页数、DPI 等配置

    // 构造器注入两个依赖
    public ResumeOcrService(AiClient aiClient, AiProperties props) {
        this.aiClient = aiClient; // 保存模型客户端
        this.props = props; // 保存配置对象
    }

    /** 识别结果：正文 + 需要提示给用户的附加说明（页数截断、部分失败、压缩等）+ 实际识别页数。 */
    public record OcrResult(String text, List<String> notes, int pages) {}

    /** 归一化后的待发送图片。degraded=true 表示因体积超限做过降采样。 */
    private record Prepared(byte[] data, String mime, boolean degraded) {}

    // 是否具备识别能力：开关打开且模型配置可用
    public boolean isAvailable() {
        return props.isOcrUsable();
    }

    // 不可用时的具体原因，按「功能是否被关闭」与「模型未配置」两种情况区分提示
    public String unavailableMessage() {
        if (!props.isOcrEnabled()) {
            return "扫描件识别已关闭（ai.ocr-enabled=false），请上传可复制文字的 PDF/DOCX 或手动填写";
        }
        return "扫描件识别需要视觉模型：请以 ai 配置启动并设置 AI_API_KEY，或上传文字版文件"; // 开关开着但模型不可用
    }

    /** OCR 功能是否被配置关闭（与「模型未配置」区分，供入口提示用）。 */
    public boolean isEnabled() {
        return props.isOcrEnabled(); // 只看开关，不看网关是否可用
    }

    /** 当前 OCR 模型名（展示用，不含密钥与网关地址）。 */
    public String modelName() {
        return props.getOcrModel(); // 配置文件中的多模态模型名
    }

    /** 配置的最多识别页数（已钳制到 1~20，供入口提示用）。 */
    public int maxPages() {
        return clamp(props.getOcrMaxPages(), 1, MAX_PAGES_CAP); // 与 recognizePdf 使用同一钳制规则
    }

    /** 图片简历（PNG/JPG）直接识别。mime 必须与文件真实格式一致。 */
    public OcrResult recognizeImage(byte[] imageBytes, String mime) {
        if (!isAvailable()) throw new BizException(unavailableMessage()); // 能力不可用：直接给出可操作提示
        BufferedImage img = decode(imageBytes); // 先解码成内存图像，失败会抛业务异常
        try {
            Prepared prepared = prepare(img); // 归一化到体积与边长限制内
            String text = callModel(prepared); // 调用多模态模型识别文字
            if (text.isBlank()) {
                throw new BizException("图片中未识别到文字，请确认图片清晰，或改用手动填写"); // 识别为空视为失败
            }
            List<String> notes = new ArrayList<>(); // 需要提示用户的附加说明
            if (prepared.degraded()) {
                notes.add("图片分辨率过高，已自动压缩后识别，复杂排版可能不准，请重点核对"); // 压缩过就提醒人工核对
            }
            return new OcrResult(text, notes, 1); // 返回正文与说明；单张图片计 1 页
        } catch (BizException e) {
            throw e; // 业务异常原样抛出，保留具体提示
        } catch (Exception e) {
            log.warn("图片识别失败：{}", e.getMessage()); // 技术异常只记日志
            throw new BizException("图片识别失败，请稍后重试或改用手动填写"); // 对外给模糊提示
        } finally {
            img.flush(); // 释放图像占用的本地内存
        }
    }

    /** 扫描件 PDF：逐页渲染后识别，最多 ai.ocr-max-pages 页（已钳制）。 */
    public OcrResult recognizePdf(byte[] pdfBytes) {
        if (!isAvailable()) throw new BizException(unavailableMessage()); // 能力不可用直接拒绝
        int pages = clamp(props.getOcrMaxPages(), 1, MAX_PAGES_CAP); // 配置可能写错，先钳制到 1~20
        int dpi = clamp(props.getOcrDpi(), MIN_DPI, MAX_DPI); // DPI 同样钳制，避免 OOM
        try (PDDocument doc = PDDocument.load(pdfBytes)) { // try-with-resources 保证文档句柄释放
            if (doc.isEncrypted()) throw new BizException("PDF 已加密，无法解析，请上传未加密文件"); // 加密文档无法渲染
            int total = doc.getNumberOfPages(); // 实际总页数
            int usePages = Math.min(pages, total); // 实际识别页数取两者较小值
            PDFRenderer renderer = new PDFRenderer(doc); // 把 PDF 页渲染成图片
            StringBuilder sb = new StringBuilder(); // 累加各页识别出的文字
            List<Integer> failedPages = new ArrayList<>(); // 记录失败的页号（从 1 开始，便于提示）
            boolean degraded = false; // 是否发生过压缩
            String firstError = null; // 只保留第一个失败原因，用于整体失败提示

            for (int i = 0; i < usePages; i++) {
                BufferedImage img = null; // 当前页图像，finally 里需要判空
                try {
                    img = renderer.renderImageWithDPI(i, dpi, ImageType.RGB); // 第 i 页（从 0 开始）按指定 DPI 渲染
                    Prepared prepared = prepare(img); // 归一化
                    degraded |= prepared.degraded(); // 任意一页被压缩就整体标记为压缩过
                    String pageText = callModel(prepared); // 识别该页
                    if (!pageText.isBlank()) sb.append(pageText).append('\n'); // 有文字才拼入，页间用换行分隔
                } catch (Exception e) {
                    // 单页失败不中断整体：记录页号，继续识别后续页
                    failedPages.add(i + 1); // 页号对外从 1 开始
                    if (firstError == null) firstError = e.getMessage(); // 只记第一个原因
                    log.warn("扫描件第 {} 页识别失败：{}", i + 1, e.getMessage()); // 服务端留痕
                } finally {
                    if (img != null) img.flush(); // 无论成功失败都释放该页图像
                }
            }

            if (sb.toString().trim().isEmpty()) {
                throw new BizException(failedPages.isEmpty()
                        ? "扫描件未识别到文字，请确认文件清晰度或改用手动填写"
                        : "扫描件识别失败：" + (firstError == null ? "请稍后重试" : firstError)); // 全空时区分「没识别到」与「都失败了」
            }

            List<String> notes = new ArrayList<>(); // 需要提示用户的附加说明
            if (usePages < total) {
                notes.add("本文件共 " + total + " 页，按配置仅识别前 " + usePages + " 页，后续页面未导入"); // 提醒有页被截断
            }
            if (!failedPages.isEmpty()) {
                notes.add("第 " + joinPages(failedPages) + " 页识别失败，其余页面已导入，请手动补全"); // 提醒部分页失败
            }
            if (degraded) {
                notes.add("部分页面分辨率过高，已自动压缩后识别，复杂排版可能不准，请重点核对"); // 提醒压缩可能影响精度
            }
            return new OcrResult(sb.toString().trim(), notes, usePages); // 去掉首尾空白后返回，带上实际识别页数
        } catch (BizException e) {
            throw e; // 业务异常原样抛出
        } catch (Exception e) {
            log.warn("扫描件识别失败：{}", e.getMessage()); // 技术异常记日志
            throw new BizException("扫描件识别失败，请稍后重试或改用手动填写"); // 对外模糊提示
        }
    }

    /* ---------------- 内部实现 ---------------- */

    // 调用模型识别单张图片，把底层异常翻译成业务异常
    private String callModel(Prepared prepared) {
        try {
            return aiClient.ocrImage(prepared.data(), prepared.mime(), props.getOcrModel()); // 传字节、MIME 与模型名
        } catch (AiClient.AiException e) {
            log.warn("OCR 调用失败：{}", e.getMessage()); // 记录网关返回的原始原因
            throw new BizException("OCR 识别失败：" + e.getMessage()); // 带上原因，便于用户判断是密钥还是网络问题
        }
    }

    // 把上传的字节解码成内存图像
    private BufferedImage decode(byte[] bytes) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes)); // 交给 ImageIO 自动识别格式
            if (img == null) throw new BizException("图片无法解码，请确认文件未损坏，或换一张 PNG/JPG 图片"); // 格式不支持时返回 null
            return img; // 解码成功
        } catch (BizException e) {
            throw e; // 保留自己抛出的提示
        } catch (Exception e) {
            throw new BizException("图片无法解码，请确认文件未损坏，或换一张 PNG/JPG 图片"); // 解码异常统一成同一提示
        }
    }

    /**
     * 归一化：单边超限先等比缩小；PNG 超出体积上限转 JPEG；仍超限才逐级降采样。
     * degraded 表示发生了降采样（可能影响识别准确率）。
     */
    private Prepared prepare(BufferedImage src) throws Exception {
        BufferedImage img = limitEdge(src); // 第一步：先把过长边压到上限内
        byte[] png = encodePng(img); // 优先用 PNG，无损且文字边缘清晰
        if (png.length <= MAX_PAGE_BYTES) return new Prepared(png, "image/png", false); // 体积达标直接返回

        byte[] jpg = encodeJpeg(img); // PNG 太大就转 JPEG，通常能显著减小体积
        if (jpg.length <= MAX_PAGE_BYTES) return new Prepared(jpg, "image/jpeg", false); // JPEG 达标即返回，未损失分辨率

        double scale = 0.8; // 还超标：从 80% 开始逐级降采样
        Prepared last = new Prepared(jpg, "image/jpeg", true); // 兜底保存最后一次结果，防止循环结束仍无可用值
        while (scale > 0.25) {
            BufferedImage small = scale(img, scale); // 按比例缩小
            byte[] data = encodeJpeg(small); // 重新编码
            small.flush(); // 及时释放临时图像
            last = new Prepared(data, "image/jpeg", true); // 记录本次结果并标记已降级
            if (data.length <= MAX_PAGE_BYTES) return last; // 达标就返回
            scale -= 0.15; // 仍超标：继续压低比例
        }
        return last; // 缩到 25% 仍超标也只能用最后一张，由调用方提示用户核对
    }

    /** 单边不超过 MAX_EDGE_PX，超出则等比缩小。 */
    private BufferedImage limitEdge(BufferedImage src) {
        int max = Math.max(src.getWidth(), src.getHeight()); // 取长边
        if (max <= MAX_EDGE_PX) return src; // 未超限：原图直接用
        return scale(src, (double) MAX_EDGE_PX / max); // 超限：按长边压到上限的比例缩小
    }

    // 编码为 PNG 字节
    private byte[] encodePng(BufferedImage img) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(); // 内存输出流承接编码结果
        ImageIO.write(img, "png", bos); // 由 ImageIO 选择 PNG 编码器
        return bos.toByteArray(); // 转成字节数组
    }

    /** JPEG 不支持透明通道，先铺白底转 RGB。 */
    private byte[] encodeJpeg(BufferedImage img) throws Exception {
        BufferedImage rgb = img; // 默认认为已是 RGB
        if (img.getType() != BufferedImage.TYPE_INT_RGB) {
            rgb = new BufferedImage(img.getWidth(), img.getHeight(), BufferedImage.TYPE_INT_RGB); // 新建 RGB 画布
            Graphics2D g = rgb.createGraphics(); // 取得绘图上下文
            g.setColor(Color.WHITE); // 背景设为白色
            g.fillRect(0, 0, img.getWidth(), img.getHeight()); // 铺满白底，避免透明区变黑
            g.drawImage(img, 0, 0, null); // 把原图画上去
            g.dispose(); // 释放绘图资源
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(); // 承接编码结果
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next(); // 显式取 JPEG 写入器，才能控制压缩质量
        ImageWriteParam param = writer.getDefaultWriteParam(); // 拿到默认参数对象
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT); // 打开手动设置压缩
        param.setCompressionQuality(JPEG_QUALITY); // 设定质量 0.9
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(bos)) {
            writer.setOutput(ios); // 绑定输出流
            writer.write(null, new IIOImage(rgb, null, null), param); // 写入图像（不写缩略图与元数据）
        } finally {
            writer.dispose(); // 释放写入器
        }
        return bos.toByteArray(); // 转成字节数组
    }

    // 等比缩放，宽高至少保留 1 像素
    private BufferedImage scale(BufferedImage src, double scale) {
        int w = Math.max(1, (int) (src.getWidth() * scale)); // 目标宽度，向下取整且不为 0
        int h = Math.max(1, (int) (src.getHeight() * scale)); // 目标高度，同上
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB); // 新建 RGB 目标图像
        Graphics2D g = out.createGraphics(); // 绘图上下文
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR); // 双线性插值，缩小后文字更平滑
        g.drawImage(src, 0, 0, w, h, null); // 拉伸绘制到目标尺寸
        g.dispose(); // 释放绘图资源
        return out; // 返回缩放结果
    }

    // 把数值钳制到 [min, max] 区间
    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value)); // 先与上界取小，再与下界取大
    }

    // 把失败页号拼成「2、5」这样的中文顿号串
    private static String joinPages(List<Integer> pages) {
        StringBuilder sb = new StringBuilder(); // 累加页号
        for (Integer p : pages) {
            if (sb.length() > 0) sb.append('、'); // 除第一个外都前置顿号
            sb.append(p); // 追加页号
        }
        return sb.toString(); // 返回拼接结果
    }
}
