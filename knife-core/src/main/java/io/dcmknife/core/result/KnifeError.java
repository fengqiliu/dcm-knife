package io.dcmknife.core.result;

import com.fasterxml.jackson.annotation.JsonInclude;

/** 结构化错误：{@code code} 是稳定的英文错误码，{@code message}、{@code hint} 是中文说明。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record KnifeError(String code, String message, String hint) {}
