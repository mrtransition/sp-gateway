package com.sp.gateway.exception;

/**
 * 请求参数与执行计划不匹配（缺必填参数、参数名对不上、类型转换失败等）。
 *
 * <p>与普通 {@link IllegalArgumentException} 分开，是为了在响应里附加一条
 * 针对性的排查提示：**改过 SP_PARAM_DEF 却忘了刷新缓存**时，网关仍持有旧执行计划，
 * 表现就是"库里明明配了 patientId，调用却报缺 P_PATIENT_ID"。
 * 这类问题单看报错信息很难联想到缓存，值得显式提示。
 *
 * <p>仍然返回 400（这是调用方可见的请求问题，不是服务故障），
 * 只是多一个 {@code hint} 字段。
 */
public class ParamBindingException extends IllegalArgumentException {

    /** 默认提示：覆盖"改库没刷新"这一最常见的成因。 */
    public static final String HINT =
            "若刚修改过 SP_PARAM_DEF / SP_METHOD_CONFIG，请刷新网关缓存后重试："
            + "POST /actuator/sp-refresh/{methodName} 或 POST /actuator/sp-refresh（全部）；"
            + "通过配置台保存则无需手动刷新。";

    public ParamBindingException(String message) {
        super(message);
    }

    public ParamBindingException(String message, Throwable cause) {
        super(message, cause);
    }
}