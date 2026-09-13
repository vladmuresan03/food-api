package com.foodfinder.personal;

import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice(basePackageClasses=PersonalController.class)
@Order(0)
public class PersonalExceptionHandler {
    @ExceptionHandler(PersonalError.class)
    public ResponseEntity<?> personal(PersonalError error) { return ResponseEntity.status(error.status).body(error.body()); }
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<?> malformed() { return personal(PersonalError.validation("body")); }
}
