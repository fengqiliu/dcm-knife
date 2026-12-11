package io.dcmknife.core.result;

import com.fasterxml.jackson.annotation.JsonInclude;

/** 结构化警告：不影响 {@code ok}，随结果一起输出。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record KnifeWarning(String code, String message, String hint) {}
