package com.foodfinder.calibration;

import com.foodfinder.personal.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController @RequestMapping("/v1")
public class CalibrationController {
    private final CalibrationService service;
    public CalibrationController(CalibrationService service){this.service=service;}
    @PostMapping("/calibration/sessions") public Object start(HttpServletRequest r,@RequestBody(required=false) Map<String,Object> body){return service.start(AnonymousSessions.require(r),body==null?Map.of():body);}
    @GetMapping("/calibration/sessions/{id}") public Object get(HttpServletRequest r,@PathVariable String id){return service.get(AnonymousSessions.require(r),id);}
    @PutMapping("/calibration/sessions/{id}/answers/{offer}") public Object answer(HttpServletRequest r,@PathVariable String id,@PathVariable String offer,@RequestBody Map<String,Object> body){
        Input.keys(body,"answer");return service.answer(AnonymousSessions.require(r),id,offer,Input.choice(body.get("answer"),"answer","like","dislike","not_tried"));}
    @DeleteMapping("/calibration/sessions/{id}/answers/{offer}") public Object delete(HttpServletRequest r,@PathVariable String id,@PathVariable String offer){return service.answer(AnonymousSessions.require(r),id,offer,null);}
    @PostMapping("/calibration/sessions/{id}/complete") public Object complete(HttpServletRequest r,@PathVariable String id){return service.complete(AnonymousSessions.require(r),id);}
    @GetMapping("/me/taste") public Object taste(HttpServletRequest r){return service.taste(AnonymousSessions.require(r));}
    @PatchMapping("/me/taste") public Object correct(HttpServletRequest r,@RequestBody Map<String,Object> body){return service.correct(AnonymousSessions.require(r),body);}
}
