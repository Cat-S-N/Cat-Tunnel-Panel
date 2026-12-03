package com.admin.common.exception;

import com.admin.common.aop.LogRedact;
import com.admin.common.lang.R;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.validation.BindingResult;
import org.springframework.validation.ObjectError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    //

    // 实体校验异常捕获
    //@ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(value = MethodArgumentNotValidException.class)
    public R MethodArgumentNotValidException(MethodArgumentNotValidException e) {
        BindingResult result = e.getBindingResult();
        String msg = result.getAllErrors().stream()
                .map(ObjectError::getDefaultMessage)
                .filter(m -> m != null && !m.isEmpty())
                .findFirst()
                .orElse("请求参数校验失败");
        log.info("实体校验异常：----------------{}", LogRedact.redact(msg));
        return R.err(500, msg);
    }

    // 未授权异常捕获
    @ExceptionHandler(value = UnauthorizedException.class)
    public R handleUnauthorizedException(UnauthorizedException e) {
        log.info("未授权异常：----------------{}", e.getMessage());
        return R.err(401, e.getMessage());
    }

    // 客户端主动断开连接（Broken pipe）不再写响应体，避免二次异常刷屏
    @ExceptionHandler(value = ClientAbortException.class)
    public void handleClientAbortException(ClientAbortException e) {
        log.debug("客户端连接已中断: {}", e.getMessage());
    }

    @ExceptionHandler(value = Exception.class)
    public R Exception(Exception e) {
        String safeMsg = LogRedact.redact(e.getMessage());
        log.info("异常：----------------{}", safeMsg, LogRedact.safe(e));
        return R.err(-2, (safeMsg == null || safeMsg.trim().isEmpty()) ? "服务器处理请求异常" : safeMsg);
    }

}