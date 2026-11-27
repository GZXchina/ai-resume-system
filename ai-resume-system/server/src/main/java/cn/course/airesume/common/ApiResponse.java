package cn.course.airesume.common;

/** 统一返回体：{ code: 0, data } 成功；{ code: 1, message } 失败（与前端约定一致）。 */
public class ApiResponse<T> {
    private int code; // 业务状态码：0 成功、1 失败，前端据此决定走正常分支还是提示错误
    private T data; // 成功时携带的业务数据，泛型让各接口复用同一个包装类
    private String message; // 失败时的可读提示语，直接展示给用户

    // 构造成功响应：只填 code 与 data，message 保持为 null（不序列化输出）
    public static <T> ApiResponse<T> ok(T data) {
        ApiResponse<T> r = new ApiResponse<>(); // 创建响应对象
        r.code = 0; // 标记成功
        r.data = data; // 放入业务数据
        return r; // 返回给控制器
    }

    // 构造失败响应：只填 code 与 message，不携带业务数据
    public static <T> ApiResponse<T> fail(String message) {
        ApiResponse<T> r = new ApiResponse<>(); // 创建响应对象
        r.code = 1; // 标记失败
        r.message = message; // 放入错误提示
        return r; // 返回给控制器
    }

    // 以下三个 getter 供 Jackson 序列化成 JSON 字段 code / data / message
    public int getCode() { return code; }
    public T getData() { return data; }
    public String getMessage() { return message; }
}
