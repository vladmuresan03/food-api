package com.foodfinder.personal;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController @RequestMapping("/v1/me")
public class SavesFeedbackController {
    private final SavesFeedbackService service;
    public SavesFeedbackController(SavesFeedbackService service){this.service=service;}
    @GetMapping("/saves") public Object list(HttpServletRequest request){return service.list(AnonymousSessions.require(request));}
    @PutMapping("/saves/{offer}") public Object put(HttpServletRequest request,@PathVariable String offer){return service.save(AnonymousSessions.require(request),offer);}
    @DeleteMapping("/saves/{offer}") public Object delete(HttpServletRequest request,@PathVariable String offer){return service.delete(AnonymousSessions.require(request),offer);}
    @PostMapping("/feedback") public Object feedback(HttpServletRequest request,@RequestHeader(value="Idempotency-Key",required=false) String key,@RequestBody Map<String,Object> body){return service.feedback(AnonymousSessions.require(request),key,body);}
}
