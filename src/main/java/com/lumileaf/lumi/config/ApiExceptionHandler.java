package com.lumileaf.lumi.config;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

import java.util.Map;

/**
 * Ensures multipart/upload exceptions on /api/** endpoints always return a structured
 * JSON error payload instead of forwarding to /error with an empty body.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<?> handleMaxUploadSize(MaxUploadSizeExceededException ex, HttpServletRequest request) throws MaxUploadSizeExceededException {
        if (!isApiRequest(request)) {
            throw ex;
        }
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(Map.of(
                "success", false,
                "message", "Uploaded file is too large. Please upload a PDF smaller than 50 MB."
        ));
    }

    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<?> handleMultipartException(MultipartException ex, HttpServletRequest request) throws MultipartException {
        if (!isApiRequest(request)) {
            throw ex;
        }
        return ResponseEntity.badRequest().body(Map.of(
                "success", false,
                "message", "Invalid file upload request: " + ex.getMessage()
        ));
    }

    private boolean isApiRequest(HttpServletRequest request) {
        String uri = request != null ? request.getRequestURI() : null;
        return uri != null && uri.startsWith("/api/");
    }
}
