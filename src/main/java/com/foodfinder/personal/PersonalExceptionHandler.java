package com.foodfinder.personal;

import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice(basePackages={"com.foodfinder.personal","com.foodfinder.discovery","com.foodfinder.catalogv1","com.foodfinder.calibration"})
@Order(0)
public class PersonalExceptionHandler {
    @ExceptionHandler(PersonalError.class)
    public ResponseEntity<?> personal(PersonalError error) { return ResponseEntity.status(error.status).body(error.body()); }
    @ExceptionHandler({org.springframework.dao.DataAccessResourceFailureException.class,
        org.springframework.dao.TransientDataAccessResourceException.class,
        org.springframework.transaction.CannotCreateTransactionException.class})
    public ResponseEntity<?> unavailable() { return personal(ApiFailures.unavailable()); }
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<?> malformed() { return personal(PersonalError.validation("body")); }
}
