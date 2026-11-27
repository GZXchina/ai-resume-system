package cn.course.airesume.common;

/** 业务异常：message 直接面向用户展示（指出具体字段/原因）。 */
public class BizException extends RuntimeException {
    // 继承运行时异常，业务代码可直接抛出、无需在方法签名上声明；
    // 消息文本会被全局异常处理器原样转成前端提示
    public BizException(String message) {
        super(message); // 保存提示语，供统一返回体输出
    }
}
