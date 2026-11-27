package cn.course.airesume.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice // 全局异常处理器：统一拦截所有控制器抛出的异常并转成 JSON 返回体
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class); // 用于记录需要人工关注的异常

    // 业务异常：属于可预期的校验失败，直接把提示语返回前端，不打错误日志
    @ExceptionHandler(BizException.class)
    public ApiResponse<Void> biz(BizException e) {
        return ApiResponse.fail(e.getMessage()); // code=1 + 具体原因，前端弹提示
    }

    // 请求体无法解析（JSON 格式错误、类型不匹配等）
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ApiResponse<Void> badBody(HttpMessageNotReadableException e) {
        return ApiResponse.fail("请求体格式不正确"); // 不暴露内部解析细节
    }

    // 上传文件超过 spring.servlet.multipart 配置的上限
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ApiResponse<Void> tooLarge(MaxUploadSizeExceededException e) {
        return ApiResponse.fail("文件不能超过 5MB"); // 提示用户换更小的简历文件
    }

    /**
     * HTTP 方法不支持（如对 /api/analyses/{id} 发 DELETE）：返回 405，而不是兜底成 500，
     * 便于前端与测试区分「接口不存在/方法不对」与「服务端异常」。
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> methodNotSupported(HttpRequestMethodNotSupportedException e) {
        log.warn("不支持的请求方法：{} {}", e.getMethod(), e.getMessage()); // 记下方法与具体路径，便于排查前端调用错误
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED) // HTTP 状态码保持语义正确（405）
                .body(ApiResponse.fail("不支持的请求方法：" + e.getMethod())); // 响应体仍走统一格式
    }

    /** 静态资源/接口路径不存在：返回 404，而不是 200 + 错误体。 */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> notFound(NoResourceFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND) // 路径确实不存在，状态码用 404
                .body(ApiResponse.fail("请求的资源不存在：" + e.getResourcePath())); // 回显缺失的路径，便于定位
    }

    // 兜底分支：所有未被上面规则命中的异常都走这里
    @ExceptionHandler(Exception.class)
    public ApiResponse<Void> unknown(Exception e) {
        // 未知异常只记日志，不把堆栈细节暴露给前端
        log.error("未处理异常", e); // 完整堆栈写入服务端日志，供开发排查
        return ApiResponse.fail("系统繁忙，请稍后重试"); // 对用户只给模糊提示，避免泄露内部实现
    }
}
