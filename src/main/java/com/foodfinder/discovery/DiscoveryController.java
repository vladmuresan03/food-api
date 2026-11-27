package com.foodfinder.discovery;

import com.foodfinder.personal.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController @RequestMapping("/v1")
public class DiscoveryController {
    private final DiscoveryService service;private final PreferencesStore preferences;
    public DiscoveryController(DiscoveryService service,PreferencesStore preferences){this.service=service;this.preferences=preferences;}
    private Object run(Map<String,Object> body,HttpServletRequest request,boolean recommendations){
        var session=(AnonymousSessions.Session)request.getAttribute(AnonymousSessions.ATTRIBUTE);
        return service.query(body,session==null?Preferences.defaults():preferences.read(session).preferences(),session!=null,recommendations,session==null?null:session.id());
    }
    @PostMapping("/offers/query") public Object query(@RequestBody Map<String,Object> body,HttpServletRequest request){return run(body,request,false);}
    @PostMapping("/recommendations") public Object recommendations(@RequestBody Map<String,Object> body,HttpServletRequest request){return run(body,request,true);}
}
