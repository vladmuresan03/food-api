package com.foodfinder.discovery;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;

/** Configured pedestrian gateway, never a driving profile relabelled as walking.
 * Request {origin:{lat,lng},destination:{lat,lng}}; response {mode:"walking",duration_seconds:N}. */
@Component
public class WalkingRouter {
    private final URI endpoint; private final ObjectMapper mapper; private final Duration timeout;
    private final HttpClient client;
    public WalkingRouter(ObjectMapper mapper,@Value("${foodfinder.routing.endpoint:}") String endpoint,
                         @Value("${foodfinder.routing.timeout-ms:1500}") int timeoutMs) {
        this.mapper=mapper;this.endpoint=endpoint.isBlank()?null:URI.create(endpoint);
        if(this.endpoint!=null && (!java.util.Set.of("http","https").contains(this.endpoint.getScheme())
            || this.endpoint.getHost()==null || this.endpoint.getUserInfo()!=null)) throw new IllegalArgumentException("Invalid routing endpoint");
        if(timeoutMs<100 || timeoutMs>10000) throw new IllegalArgumentException("Routing timeout out of range");
        timeout=Duration.ofMillis(timeoutMs);client=HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    }
    public Integer minutes(double lat,double lng,double toLat,double toLng) {
        if(endpoint==null)return null;
        try {
            var request=HttpRequest.newBuilder(endpoint).timeout(timeout).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of("origin",Map.of("lat",lat,"lng",lng),"destination",Map.of("lat",toLat,"lng",toLng))))).build();
            var response=client.send(request,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()!=200 || response.body().length()>16384)return null;
            var body=mapper.readTree(response.body());
            if(!body.path("mode").asText().equals("walking") || !body.path("duration_seconds").isNumber())return null;
            double seconds=body.path("duration_seconds").asDouble();
            return Double.isFinite(seconds)&&seconds>=0&&seconds<=14400?(int)Math.ceil(seconds/60):null;
        } catch(InterruptedException e){Thread.currentThread().interrupt();return null;}
        catch(Exception e){return null;}
    }
}
