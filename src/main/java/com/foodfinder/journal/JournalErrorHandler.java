package com.foodfinder.journal;

import com.foodfinder.photo.PhotoController;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice(assignableTypes={JournalController.class, PhotoController.class})
public class JournalErrorHandler {
    @ExceptionHandler(JournalException.class)
    public ResponseEntity<ProblemDetail> journalError(JournalException e) {
        return ResponseEntity.status(e.status()).cacheControl(CacheControl.noStore())
                .body(ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(e.status()), e.getMessage()));
    }
}
