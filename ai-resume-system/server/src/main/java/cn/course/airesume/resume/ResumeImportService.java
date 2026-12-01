package cn.course.airesume.resume;

import cn.course.airesume.common.BizException;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.parsers.SAXParserFactory;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.xml.sax.Attributes;
import org.xml.sax.helpers.DefaultHandler;

/**
 * 简历文件导入（FR-RESUME-04/05）：把 PDF / DOCX / DOC / TXT / 图片中的文字解析成结构化草稿。
 * 只做「提取 + 启发式识别」，不直接入库；识别不确定的字段通过 warnings 交给学生确认。
 * 安全约束：扩展名白名单、校验文件头、限制 5MB 与解压后大小、XML 禁用 DTD/外部实体。
 * 扫描件与图片走多模态 OCR（{@link ResumeOcrService}），文字版文件优先用本地解析。
 * v2.8 起增加「OCR 识别」入口：{@code ocr=true} 时 PDF 与图片一律交给模型识别，并在返回中说明文字来源。
 */
@Service // 导入服务：负责格式判定、文本抽取与草稿启发式识别
public class ResumeImportService {
    private static final long MAX_FILE_BYTES = 5L * 1024 * 1024; // 上传文件大小上限 5MB
    private static final int MAX_TEXT_CHARS = 20000; // 参与解析的正文上限，超长部分截断
    private static final int MAX_PREVIEW_CHARS = 600; // 返回给前端预览的字符数
    private static final int MAX_DOCX_XML_BYTES = 8 * 1024 * 1024; // 解压后正文 XML 上限，防压缩炸弹
    /** OCR 入口接受的扩展名：图片与 PDF；Word/文本文件没有像素，识别无意义。 */
    private static final Set<String> OCR_EXTS = Set.of("pdf", "png", "jpg", "jpeg");

    private final ResumeOcrService ocrService; // 扫描件与图片的识别能力

    // 注入 OCR 服务
    public ResumeImportService(ResumeOcrService ocrService) {
        this.ocrService = ocrService; // 保存引用
    }

    /**
     * 文字来源说明（FR-RESUME-05）：engine 取 ocr / text-layer / docx / doc / txt；
     * ocrUsed 表示文字由模型识别得到；pages 为 OCR 实际识别页数（图片为 1）；model 为识别所用模型。
     */
    public record Meta(String engine, boolean ocrUsed, int pages, String model) {}

    /** 文本抽取结果：notes 非空时合并进 warnings（如 OCR 提示）；meta 描述文字是怎么来的。 */
    private record Extracted(String text, List<String> notes, Meta meta) {}

    /** 普通「从文件导入」入口：文字版文件本地解析，图片与无文字层的扫描件自动转 OCR。 */
    public Map<String, Object> parse(MultipartFile file) {
        return parse(file, false); // 不要求 OCR
    }

    /**
     * 导入主流程：读文件 → 判格式 → 抽文本 → 归一化 → 识别字段 → 组装返回。
     * @param ocrRequested true 表示来自前端「OCR 识别」入口：PDF 与图片一律走模型识别（跳过文字层），
     *                    可覆盖「PDF 文字层乱码」等需要强制识别的场景；Word/文本文件直接拒绝。
     */
    public Map<String, Object> parse(MultipartFile file, boolean ocrRequested) {
        byte[] bytes = readBytes(file); // 读取并校验大小
        String fileName = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().trim(); // 原文件名，前端展示用
        String ext = extensionOf(fileName); // 取小写扩展名
        // 文件头纠错：Word「另存为」时偶有扩展名与实际格式不符（.doc 实为 docx 或相反）
        if (("doc".equals(ext) || "docx".equals(ext)) && bytes.length > 8) {
            boolean ole2 = isOle2(bytes); // 老版二进制 Word 的文件头
            boolean zip = bytes[0] == 'P' && bytes[1] == 'K'; // 新版 docx 本质是 zip，以 PK 开头
            if (ole2 && "docx".equals(ext)) ext = "doc"; // 头是 OLE2 但扩展名写 docx：按 doc 处理
            else if (zip && "doc".equals(ext)) ext = "docx"; // 头是 zip 但扩展名写 doc：按 docx 处理
        }
        if (!Set.of("pdf", "docx", "doc", "txt", "png", "jpg", "jpeg").contains(ext)) {
            throw new BizException("仅支持 PDF、DOCX、DOC、TXT 与图片（PNG/JPG）格式的简历文件"); // 白名单之外的格式一律拒绝
        }
        if (ocrRequested && !OCR_EXTS.contains(ext)) {
            throw new BizException("OCR 识别仅支持图片（PNG/JPG）与 PDF 扫描件，Word/文本文件请使用「从文件导入」"); // OCR 入口的格式边界
        }

        final String fext = ext; // lambda 内需要 effectively final
        Extracted extracted = switch (fext) { // 按扩展名分发到对应的抽取实现
            case "pdf" -> extractPdf(bytes, ocrRequested); // PDF：普通导入先试文字层、必要时转 OCR；OCR 入口直接识别
            case "docx" -> extractDocx(bytes); // DOCX：解 zip 读正文 XML
            case "doc" -> extractDoc(bytes); // DOC：POI HWPF 抽取
            case "png", "jpg", "jpeg" -> extractImage(bytes, fext); // 图片：走多模态 OCR
            default -> new Extracted(decodeText(bytes), List.of(), new Meta("txt", false, 0, null)); // 其余（txt）：按文本解码
        };
        String text = normalize(extracted.text()); // 统一换行、空白与不可见字符
        if (text.length() < 20) {
            throw new BizException("未能从文件中提取到有效文字，请确认文件内容或改用手动填写"); // 太短说明没抽到正文
        }
        boolean truncated = text.length() > MAX_TEXT_CHARS; // 是否发生截断
        if (truncated) text = text.substring(0, MAX_TEXT_CHARS); // 只保留前 2 万字参与识别

        List<String> warnings = new ArrayList<>(); // 需要提醒用户确认的内容
        Draft draft = buildDraft(text, warnings); // 启发式识别各字段
        // OCR 等附加提示置于最前，确保用户先看到
        if (extracted.notes() != null && !extracted.notes().isEmpty()) {
            warnings.addAll(0, extracted.notes()); // 插到列表最前面
        }
        warnings.add("导入结果为草稿：请逐项核对姓名、求职意向、联系方式后再保存"); // 固定提示：结果需人工确认
        warnings.add("教育经历不会自动识别，请在表单中补充"); // 固定提示：教育经历需手填
        if (truncated) warnings.add("简历文字超过 2 万字，仅解析前 2 万字"); // 截断时要告知

        Map<String, Object> data = new LinkedHashMap<>(); // 返回给前端的数据
        data.put("fileName", fileName); // 原文件名
        data.put("fileType", fext); // 实际判定的类型（可能与扩展名不同）
        data.put("textLength", text.length()); // 参与解析的文本长度
        data.put("personName", draft.personName); // 识别出的姓名
        data.put("target", draft.target); // 识别出的求职意向
        data.put("phone", draft.phone); // 识别出的手机号
        data.put("email", draft.email); // 识别出的邮箱
        data.put("summary", draft.summary); // 识别出的自我评价
        data.put("skills", draft.skills); // 识别出的技能
        data.put("projects", draft.projects); // 识别出的项目经历
        data.put("warnings", warnings); // 全部提醒
        data.put("textPreview", text.substring(0, Math.min(MAX_PREVIEW_CHARS, text.length()))); // 截取预览，供用户判断解析是否正确
        data.put("ocr", ocrInfo(ocrRequested, extracted.meta())); // 文字来源说明（供 OCR 入口展示识别方式）
        return data; // 返回草稿，不写库
    }

    /** OCR 能力状态（FR-RESUME-05 入口用）：只返回开关、模型名、页数上限与原因，不含密钥与网关地址。 */
    public Map<String, Object> ocrStatus() {
        boolean available = ocrService.isAvailable(); // 开关 + 网关配置同时满足才可用
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("available", available); // 是否可识别
        m.put("enabled", ocrService.isEnabled()); // 开关是否打开（与「模型未配置」区分）
        m.put("model", ocrService.modelName()); // 多模态模型名
        m.put("maxPages", ocrService.maxPages()); // 最多识别页数
        m.put("message", available ? "OCR 可用：图片与扫描件将由多模态模型识别" : ocrService.unavailableMessage()); // 原因或可用说明
        return m;
    }

    // 组装返回给前端的文字来源说明
    private Map<String, Object> ocrInfo(boolean requested, Meta meta) {
        Map<String, Object> ocr = new LinkedHashMap<>();
        ocr.put("requested", requested); // 是否来自 OCR 入口
        ocr.put("available", ocrService.isAvailable()); // 当前是否具备识别能力
        ocr.put("used", meta.ocrUsed()); // 本次文字是否来自模型识别
        ocr.put("engine", meta.engine()); // ocr / text-layer / docx / doc / txt
        ocr.put("pages", meta.pages()); // OCR 识别页数（图片为 1，非 OCR 为 0 或检查页数）
        ocr.put("model", meta.ocrUsed() ? meta.model() : null); // 模型名只在识别时返回
        return ocr;
    }

    // 手机号：前后不能紧邻数字，避免从更长的数字串中截取
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d{9})(?!\\d)");
    // 邮箱：常规的「本地部分@域名.后缀」形式
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    // 求职意向：兼容多种常见标题写法，冒号可有可无，后面跟 2~50 字
    private static final Pattern TARGET = Pattern.compile("(?:求职意向|应聘岗位|目标岗位|意向岗位)\\s*[:：]?\\s*(.{2,50})");
    // 时间段：如「2023.09-2024.06」「2022年3月 - 至今」
    private static final Pattern PERIOD = Pattern.compile(
            "(20\\d{2}\\s*[.\\-/年]\\s*\\d{1,2}\\s*(?:[-~至]\\s*(?:20\\d{2}\\s*[.\\-/年]\\s*\\d{1,2}|至今))?)");

    /** 常见技能词典：按长度倒序匹配，命中后遮蔽原文，避免 Spring 与 Spring Boot 重复计数。 */
    private static final List<String> SKILL_DICT = List.of(
            "Spring Boot", "Spring Cloud", "MyBatis", "PostgreSQL", "Elasticsearch", "RabbitMQ",
            "Kubernetes", "JavaScript", "TypeScript", "数据结构", "计算机网络", "操作系统",
            "微服务", "分布式", "并发", "算法", "Java", "Python", "Redis", "MySQL", "MongoDB",
            "Kafka", "Docker", "Linux", "Maven", "Git", "JVM", "Vue", "React", "Node.js",
            "Django", "Flask", "Go", "C++", "C#", "PHP", "HTML", "CSS", "Nginx", "Spring");

    // 常见小节标题：用于判断段落边界，遇到这些行说明上一节结束
    private static final List<String> SECTION_HEADS = List.of(
            "教育经历", "教育背景", "项目经历", "项目经验", "实习经历", "工作经历", "实践经历",
            "技能清单", "专业技能", "技能特长", "荣誉奖项", "获奖情况", "自我评价", "个人评价");

    // 解析草稿：字段与前端表单一一对应，供用户确认后调保存接口
    public static class Draft {
        public String personName = ""; // 姓名
        public String target = ""; // 求职意向
        public String phone = ""; // 手机号
        public String email = ""; // 邮箱
        public String summary = ""; // 自我评价
        public List<String> skills = new ArrayList<>(); // 技能关键词
        public List<Map<String, String>> projects = new ArrayList<>(); // 项目/实习经历
    }

    /* ---------------- 文件读取与校验 ---------------- */

    // 读取上传内容并做大小与空值校验
    private byte[] readBytes(MultipartFile file) {
        if (file == null || file.isEmpty()) throw new BizException("请选择要导入的文件"); // 未选择文件
        if (file.getSize() > MAX_FILE_BYTES) throw new BizException("文件不能超过 5MB"); // 先按声明的长度快速拦截
        try (InputStream in = file.getInputStream()) {
            byte[] bytes = in.readAllBytes(); // 全部读入内存（已受 5MB 限制）
            if (bytes.length > MAX_FILE_BYTES) throw new BizException("文件不能超过 5MB"); // 再按实际字节数复核，防止声明值造假
            return bytes; // 返回文件内容
        } catch (BizException e) {
            throw e; // 保留业务提示
        } catch (Exception e) {
            throw new BizException("文件读取失败，请重新选择"); // IO 异常统一提示
        }
    }

    // 取小写扩展名；没有点则返回空串
    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.'); // 最后一个点的位置
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT); // 只取点后部分并转小写
    }

    // PDF 抽取：普通导入先按文字层取文本，整份接近空白则判定为扫描件并转 OCR；OCR 入口跳过文字层直接识别
    private Extracted extractPdf(byte[] bytes, boolean forceOcr) {
        if (bytes.length < 4 || bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D' || bytes[3] != 'F') {
            throw new BizException("文件不是有效的 PDF，请检查后重试"); // 校验 %PDF 文件头
        }
        if (forceOcr) {
            // OCR 入口：整份按扫描件处理，覆盖「文字层乱码 / 只有页眉有字」等需要强制识别的场景
            if (!ocrService.isAvailable()) {
                throw new BizException("OCR 识别不可用：" + ocrService.unavailableMessage()); // 不可用时给出可操作的原因
            }
            ResumeOcrService.OcrResult ocr = ocrService.recognizePdf(bytes); // 转交 OCR 逐页识别（加密、损坏由其报错）
            List<String> notes = new ArrayList<>(); // 附加说明
            notes.add("本 PDF 已按 OCR 模式识别（未读取文字层），请重点核对文字准确性"); // 提醒结果是识别得来
            notes.addAll(ocr.notes()); // 合并 OCR 内部的提示（页数截断、部分失败等）
            return new Extracted(ocr.text(), notes, new Meta("ocr", true, ocr.pages(), ocrService.modelName())); // 返回 OCR 文本与来源说明
        }
        String text; // 抽取出的正文
        int pageCount; // 总页数
        List<Integer> blankPages = new ArrayList<>(); // 未取到文字的页码
        int textPages = 0; // 有足够文字的页数
        try (PDDocument doc = PDDocument.load(bytes)) {
            if (doc.isEncrypted()) throw new BizException("PDF 已加密，无法解析，请上传未加密文件"); // 加密文档无法抽取
            pageCount = doc.getNumberOfPages(); // 记录总页数
            int scanPages = Math.min(10, pageCount); // 最多检查前 10 页，避免大文件耗时
            PDFTextStripper stripper = new PDFTextStripper(); // PDF 文字抽取器
            StringBuilder sb = new StringBuilder(); // 累加各页文本
            // 逐页统计字符数：整份接近空白才算扫描件，个别空白页只提示、不误走 OCR
            for (int p = 1; p <= scanPages; p++) {
                stripper.setStartPage(p); // 只处理当前页
                stripper.setEndPage(p); // 与起始页相同即单页
                String pageText = stripper.getText(doc); // 抽取该页文字
                if (normalize(pageText).length() >= 50) textPages++; // 该页文字足够，计入有效页
                else blankPages.add(p); // 否则记为空白页
                sb.append(pageText).append('\n'); // 拼入总文本，页间换行
            }
            text = sb.toString(); // 得到前若干页的正文
        } catch (BizException e) {
            throw e; // 保留业务提示
        } catch (Exception e) {
            throw new BizException("PDF 解析失败，请确认文件未损坏后重试"); // 解析异常统一提示
        }

        String normalized = normalize(text); // 归一化后再判断长度
        // 无文字层判定：整体不足 20 字，或所有页都低于 50 字且总长不足 200 字（典型“只有页眉的扫描件”）
        boolean scanned = normalized.length() < 20 || (textPages == 0 && normalized.length() < 200);
        if (scanned) {
            if (!ocrService.isAvailable()) {
                throw new BizException("PDF 未提取到文字，可能是扫描件。" + ocrService.unavailableMessage()); // 无文字层且 OCR 不可用：说明原因
            }
            ResumeOcrService.OcrResult ocr = ocrService.recognizePdf(bytes); // 转交 OCR 逐页识别
            List<String> notes = new ArrayList<>(); // 附加说明
            notes.add("本文件为扫描件，已通过 OCR 识别，请重点核对文字准确性"); // 提醒结果是识别得来
            notes.addAll(ocr.notes()); // 合并 OCR 内部的提示（页数截断、部分失败等）
            return new Extracted(ocr.text(), notes, new Meta("ocr", true, ocr.pages(), ocrService.modelName())); // 返回 OCR 文本
        }
        List<String> notes = new ArrayList<>(); // 文字版 PDF 的附加说明
        if (!blankPages.isEmpty()) {
            notes.add("第 " + joinPages(blankPages) + " 页未提取到文字（可能是扫描图），如内容缺失请补充录入"); // 部分页空白时提醒
        }
        return new Extracted(text, notes, new Meta("text-layer", false, pageCount, null)); // 返回文字层抽到的正文
    }

    // DOCX 抽取：docx 是 zip 包，只读 word/document.xml
    private Extracted extractDocx(byte[] bytes) {
        if (bytes.length < 2 || bytes[0] != 'P' || bytes[1] != 'K') {
            throw new BizException("文件不是有效的 DOCX，请检查后重试"); // 校验 zip 文件头
        }
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry; // 逐个遍历压缩包内的条目
            while ((entry = zip.getNextEntry()) != null) {
                if (!"word/document.xml".equals(entry.getName())) continue; // 只关心正文 XML
                byte[] xml = zip.readNBytes(MAX_DOCX_XML_BYTES + 1); // 多读 1 字节用于判断是否超限
                if (xml.length > MAX_DOCX_XML_BYTES) throw new BizException("文档内容过大，无法解析"); // 超限即拒绝，防压缩炸弹
                return new Extracted(parseDocumentXml(xml), List.of(), new Meta("docx", false, 0, null)); // 解析正文并直接返回
            }
        } catch (BizException e) {
            throw e; // 保留业务提示
        } catch (Exception e) {
            throw new BizException("DOCX 解析失败，请确认文件未损坏后重试"); // zip 解压异常
        }
        throw new BizException("不是有效的 DOCX（缺少正文），请另存为 .docx 后重新上传"); // 循环结束仍未找到正文
    }

    /** Word 97-2003 二进制格式（.doc）：POI HWPF 抽取正文。 */
    private Extracted extractDoc(byte[] bytes) {
        if (!isOle2(bytes)) {
            throw new BizException("文件不是有效的 DOC（Word 97-2003），请检查后重试"); // 校验 OLE2 文件头
        }
        try (HWPFDocument doc = new HWPFDocument(new ByteArrayInputStream(bytes))) {
            String text = new WordExtractor(doc).getText(); // 抽取纯文本
            return new Extracted(text, List.of(), new Meta("doc", false, 0, null)); // 无附加说明
        } catch (EncryptedDocumentException e) {
            throw new BizException("DOC 已加密，无法解析，请解除密码后重试"); // 加密文档单独提示
        } catch (Exception e) {
            throw new BizException("DOC 解析失败，请确认文件未损坏，或另存为 .docx 后重试"); // 其他异常提示另存为 docx
        }
    }

    /** 图片简历（PNG/JPG）：交给多模态模型 OCR。按文件头判定真实格式，MIME 必须与内容一致。 */
    private Extracted extractImage(byte[] bytes, String ext) {
        String mime; // 传给模型的 MIME 类型
        if (isPng(bytes)) mime = "image/png"; // 文件头是 PNG
        else if (isJpeg(bytes)) mime = "image/jpeg"; // 文件头是 JPEG
        else throw new BizException("文件不是有效的 PNG/JPG 图片，请检查后重试"); // 两者都不是则拒绝（扩展名不可信）
        ResumeOcrService.OcrResult ocr = ocrService.recognizeImage(bytes, mime); // 调用 OCR
        List<String> notes = new ArrayList<>(); // 附加说明
        notes.add("本文件为图片简历，已通过 OCR 识别，请重点核对姓名、联系方式与技能"); // 提醒人工核对关键字段
        notes.addAll(ocr.notes()); // 合并 OCR 内部提示
        return new Extracted(ocr.text(), notes, new Meta("ocr", true, ocr.pages(), ocrService.modelName())); // 返回识别结果与来源说明
    }

    // 判断是否为 OLE2 复合文档（老版 .doc / .xls 的通用文件头）
    private static boolean isOle2(byte[] b) {
        return b.length > 4 && (b[0] & 0xFF) == 0xD0 && (b[1] & 0xFF) == 0xCF
                && (b[2] & 0xFF) == 0x11 && (b[3] & 0xFF) == 0xE0; // 与 0xFF 做与运算把 byte 转成无符号整数再比较
    }

    // 判断 PNG 文件头
    private static boolean isPng(byte[] b) {
        return b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G';
    }

    // 判断 JPEG 文件头（FF D8 FF）
    private static boolean isJpeg(byte[] b) {
        return b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF;
    }

    /** 从 word/document.xml 提取段落文本，禁用 DTD 与外部实体。 */
    private String parseDocumentXml(byte[] xml) throws Exception {
        SAXParserFactory factory = SAXParserFactory.newInstance(); // 创建 SAX 解析器工厂
        factory.setNamespaceAware(true); // 开启命名空间，便于按 localName 判断标签
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); // 禁止 DOCTYPE，防 XXE
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false); // 关闭外部通用实体
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false); // 关闭外部参数实体
        StringBuilder out = new StringBuilder(); // 收集正文文字
        factory.newSAXParser().parse(new ByteArrayInputStream(xml), new DefaultHandler() {
            private boolean inText = false; // 当前是否位于 <w:t> 文本节点内

            @Override
            public void startElement(String uri, String localName, String qName, Attributes attributes) {
                if ("t".equals(localName)) inText = true; // 进入文本节点，开始收集字符
                if ("tab".equals(localName)) out.append(' '); // 制表符转成一个空格
            }

            @Override
            public void characters(char[] ch, int start, int length) {
                if (inText) out.append(ch, start, length); // 只在文本节点内追加字符，跳过标签与属性
            }

            @Override
            public void endElement(String uri, String localName, String qName) {
                if ("t".equals(localName)) inText = false; // 离开文本节点
                if ("p".equals(localName)) out.append('\n'); // 段落结束补换行，保留行结构
            }
        });
        String text = out.toString(); // 得到整篇正文
        if (normalize(text).length() < 20) throw new BizException("DOCX 未提取到有效文字，请检查文档内容"); // 文字过少视为无效文档
        return text; // 返回正文
    }

    /** TXT 优先 UTF-8，失败回退 GBK（兼容 Windows 记事本保存的中文文本）；顺带剥离 UTF-8 BOM。 */
    private String decodeText(byte[] bytes) {
        String text; // 解码结果
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString(); // 严格模式解码，遇到非法字节会抛异常
        } catch (Exception e) {
            text = new String(bytes, Charset.forName("GBK")); // UTF-8 解不了，按 GBK 再试
        }
        if (text.indexOf('\uFFFD') >= 0) text = new String(bytes, Charset.forName("GBK")); // 出现替换字符说明解码有误，改用 GBK
        // Java 的 UTF-8 解码器不消费 BOM，残留的 U+FEFF 会污染首行（如姓名识别）
        if (text.startsWith("\uFEFF")) text = text.substring(1); // 去掉开头的 BOM
        return text; // 返回解码文本
    }

    // 把页码列表拼成「2、5」的中文顿号串
    private static String joinPages(List<Integer> pages) {
        StringBuilder sb = new StringBuilder(); // 累加页码
        for (Integer p : pages) {
            if (sb.length() > 0) sb.append('、'); // 除第一个外前置顿号
            sb.append(p); // 追加页码
        }
        return sb.toString(); // 返回拼接结果
    }

    /* ---------------- 文本 → 草稿 ---------------- */

    // 从正文里启发式识别各字段，并把不确定项写入 warnings
    private Draft buildDraft(String text, List<String> warnings) {
        Draft d = new Draft(); // 待填充的草稿
        List<String> lines = Arrays.stream(text.split("\n"))
                .map(String::trim).filter(s -> !s.isEmpty()).limit(400).toList(); // 按行拆分、去空白、丢空行并限制 400 行

        Matcher pm = PHONE.matcher(text); // 全文找手机号
        if (pm.find()) d.phone = pm.group(1); // 取第一个命中的号码
        Matcher em = EMAIL.matcher(text); // 全文找邮箱
        if (em.find()) d.email = em.group(); // 取第一个命中的邮箱

        for (String line : lines) {
            Matcher tm = TARGET.matcher(line); // 逐行找求职意向
            if (tm.find()) {
                String t = tm.group(1).trim(); // 取得冒号后的内容
                t = t.split("(电话|手机|邮箱|联系方式)")[0].trim(); // 同一行后面常跟联系方式，切掉
                d.target = t.length() > 50 ? t.substring(0, 50) : t; // 超长截断
                break; // 只取第一个，避免后面的相似行覆盖
            }
        }
        d.personName = guessName(lines); // 从开头几行猜姓名
        d.summary = guessSummary(lines); // 从小节前的散文中拼自我评价
        d.skills = guessSkills(text); // 用词典 + 技能小节抽取技能
        d.projects = guessProjects(lines); // 从项目小节抽取项目经历

        if (d.personName.isBlank()) warnings.add("未识别到姓名，请手动填写"); // 逐项提示缺失
        if (d.target.isBlank()) warnings.add("未识别到求职意向，请手动填写");
        if (d.phone.isBlank() && d.email.isBlank()) warnings.add("未识别到手机号或邮箱，请手动填写"); // 两者都没有才提示
        if (d.skills.isEmpty()) warnings.add("未识别到技能关键词，请手动补充");
        if (d.projects.isEmpty()) warnings.add("未识别到项目/实习经历，请手动补充");
        return d; // 返回草稿
    }

    // 猜姓名：只看前 8 行，排除标题、联系方式等干扰行
    private String guessName(List<String> lines) {
        for (String line : lines.subList(0, Math.min(8, lines.size()))) {
            String s = line.replaceAll("\\s+", "").replaceFirst("^(姓名|名字)[:：]?", ""); // 去掉所有空白与「姓名：」前缀
            if (s.length() < 2 || s.length() > 20) continue; // 姓名长度不合常理：跳过
            if (s.matches(".*(简历|求职|个人|联系|电话|邮箱|@|http|意向|应聘|技能|教育|项目|经历|简介|评价|证书).*")) continue; // 命中这些词说明是标题或信息行
            if (s.matches(".*\\d.*")) continue; // 含数字的通常不是姓名
            return s; // 通过全部过滤即认定为姓名
        }
        return ""; // 没找到返回空串，由上层提示手填
    }

    // 猜自我评价：取第一个小节标题前、看起来像自然语言的短段落
    private String guessSummary(List<String> lines) {
        StringBuilder sb = new StringBuilder(); // 累加候选段落
        for (String line : lines) {
            if (isSectionHead(line)) break; // 遇到小节标题说明头部区域结束
            if (line.matches(".*(简历|求职意向|应聘岗位|目标岗位).*")) continue; // 跳过标题类行
            if (line.matches(".*(1[3-9]\\d{9}|@|20\\d{2}).*")) continue; // 跳过含手机号、邮箱、年份的行
            if (line.length() < 6) continue; // 太短的行信息量不足
            if (sb.length() > 0) sb.append(' '); // 段间补空格
            sb.append(line); // 累加
            if (sb.length() >= 160) break; // 够长就停止，避免把整页都当简介
        }
        String s = sb.toString().trim(); // 去掉首尾空白
        if (s.length() > 200) s = s.substring(0, 200); // 与表单 5000 字上限相比这里更保守，只截前 200 字
        return s; // 返回简介
    }

    // 猜技能：先用词典匹配并遮蔽已命中的片段，再补充技能小节里的自定义词
    private List<String> guessSkills(String text) {
        String masked = text; // 遮蔽后的文本，避免长短词重复计数
        List<String> hits = new ArrayList<>(); // 命中的技能
        List<String> dict = new ArrayList<>(SKILL_DICT); // 词典副本（List.of 不可排序）
        dict.sort(Comparator.comparingInt(String::length).reversed()); // 按长度倒序，优先匹配更长的技能名
        for (String skill : dict) {
            Pattern p = Pattern.compile("(?i)(?<![A-Za-z0-9])" + Pattern.quote(skill) + "(?![A-Za-z0-9])"); // 忽略大小写，前后不能紧邻字母数字（避免 Java 命中 JavaScript）
            Matcher m = p.matcher(masked); // 在遮蔽后文本上匹配
            boolean found = false; // 本次是否命中
            while (m.find()) {
                found = true; // 标记命中
                masked = masked.substring(0, m.start()) + " ".repeat(m.end() - m.start()) + masked.substring(m.end()); // 用等长空格替换命中片段，保持下标不变
                m = p.matcher(masked); // 文本已变，重新构建匹配器
            }
            if (found) hits.add(skill); // 命中则加入结果
        }
        // “技能：Java、Spring Boot、MySQL” 中词典未覆盖的词也保留
        Matcher km = Pattern.compile("(?:技能清单|专业技能|技能特长|技能)\\s*[:：]\\s*([^\\n]{2,200})").matcher(text);
        if (km.find()) {
            for (String part : km.group(1).split("[、,，;；/|]")) { // 按各种分隔符拆分
                String s = part.trim(); // 去空格
                if (s.length() >= 2 && s.length() <= 30 && hits.stream().noneMatch(h -> h.equalsIgnoreCase(s))) {
                    hits.add(s); // 长度合理且未重复则补充
                }
                if (hits.size() >= 15) break; // 最多保留 15 条，避免刷屏
            }
        }
        // 去掉被更长技能名包含的短词（如同时命中 Spring Boot 与 Spring 时只保留前者）
        return hits.stream()
                .filter(h -> hits.stream().noneMatch(o -> !o.equals(h)
                        && o.toLowerCase(Locale.ROOT).contains(h.toLowerCase(Locale.ROOT)))) // 只保留不被其他命中项包含的
                .limit(15).toList(); // 再兜底限制数量
    }

    // 猜项目经历：先定位项目小节，再按「标题行 + 描述行」切分成最多 3 条
    private List<Map<String, String>> guessProjects(List<String> lines) {
        int start = -1; // 项目小节的起始行下标
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i); // 当前行
            if (l.matches(".*(项目经历|项目经验|实践经历).*") && l.length() <= 20) { start = i + 1; break; } // 短行且含关键词，认定为小节标题
        }
        List<Map<String, String>> projects = new ArrayList<>(); // 解析出的项目
        if (start < 0) return projects; // 没有项目小节：返回空列表，由上层提示补充

        String[] title = {""}; // 用单元素数组承载可变的当前项目标题（lambda 之外也能改）
        StringBuilder desc = new StringBuilder(); // 当前项目的描述缓冲
        for (int i = start; i < lines.size() && projects.size() < 3; i++) {
            String line = lines.get(i); // 当前行
            if (isSectionHead(line)) {
                flushProject(projects, title, desc); // 遇到下一个小节：先把当前项目落盘
                break; // 项目小节结束
            }
            boolean dateLine = line.matches("^20\\d{2}.*") || line.matches("^\\d{4}[.\\-/年].*"); // 以年份开头的行通常是时间
            boolean bullet = line.matches("^[·•\\-*].*"); // 以符号开头的行是描述项
            boolean sentence = line.endsWith("。") || line.endsWith("；") || line.endsWith(";"); // 以标点结尾的句子
            boolean looksTitle = !dateLine && !bullet && !sentence && line.length() <= 30; // 三者都不是且较短：可能是标题
            if (looksTitle && !title[0].isBlank() && desc.length() > 0) {
                flushProject(projects, title, desc); // 已有标题和描述又遇到新标题：切成两条
                if (projects.size() >= 3) break; // 已满 3 条，提前结束
            }
            if (title[0].isBlank()) {
                title[0] = line; // 还没有标题：当前行作为标题
            } else {
                desc.append(line).append(' '); // 已有标题：当前行归入描述
            }
        }
        if (projects.size() < 3) flushProject(projects, title, desc); // 循环正常结束，把最后一个项目落盘
        return projects; // 返回最多 3 条项目
    }

    // 把缓冲中的项目写入结果集并清空缓冲
    private void flushProject(List<Map<String, String>> projects, String[] title, StringBuilder desc) {
        if (title[0].isBlank()) return; // 没有标题说明缓冲为空，直接返回
        projects.add(project(title[0], desc.toString())); // 组装并加入
        title[0] = ""; // 清空标题，准备下一条
        desc.setLength(0); // 清空描述缓冲
    }

    // 把标题与描述组装成前端需要的项目对象，并尝试从中拆出时间段
    private Map<String, String> project(String title, String desc) {
        Map<String, String> m = new LinkedHashMap<>(); // 保证字段顺序稳定
        String text = desc.trim(); // 描述去首尾空白
        String period = ""; // 时间段，默认空
        Matcher pm = PERIOD.matcher(text); // 在描述里找时间段
        if (pm.find()) {
            period = pm.group(1).trim(); // 取出时间段
            if (text.startsWith(period)) text = text.substring(period.length()).trim(); // 时间段在开头时从描述中去掉，避免重复展示
        }
        if (text.length() > 1000) text = text.substring(0, 1000); // 与表单描述上限一致
        m.put("title", title.length() > 80 ? title.substring(0, 80) : title); // 标题超长截断
        m.put("role", ""); // 角色无法可靠识别，留空由用户补
        m.put("period", period); // 识别出的时间段
        m.put("desc", text); // 描述正文
        return m; // 返回项目对象
    }

    // 判断是否为小节标题：短行且包含已知标题词
    private boolean isSectionHead(String line) {
        return line.length() <= 8 && SECTION_HEADS.stream().anyMatch(line::contains);
    }

    // 文本归一化：统一换行符、把全角/不换行空格转普通空格、压缩连续空白与空行
    private static String normalize(String text) {
        if (text == null) return ""; // 空值转空串
        return text.replace("\r\n", "\n").replace('\r', '\n') // Windows/Mac 换行统一成 \n
                .replace('\u00A0', ' ').replace('\u3000', ' ') // 不换行空格与全角空格转普通空格
                .replaceAll("[ \\t]+", " ") // 连续空格与制表符压成一个空格
                .replaceAll("\\n{3,}", "\n\n") // 三个以上换行压成两个，保留段落感
                .trim(); // 去掉首尾空白
    }
}
