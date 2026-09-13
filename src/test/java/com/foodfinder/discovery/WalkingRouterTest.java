package com.foodfinder.discovery;

import org.junit.jupiter.api.Test;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.json.JsonMapper;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class WalkingRouterTest {
    @Test void onlyPedestrianResponsesAreAcceptedAndOutagesDegrade()throws Exception{
        var response=new AtomicReference<>("{\"mode\":\"walking\",\"duration_seconds\":121}");
        var request=new AtomicReference<String>();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/walk",exchange->{request.set(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));byte[] body=response.get().getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);exchange.close();});server.start();
        var router=new WalkingRouter(JsonMapper.builder().build(),"http://127.0.0.1:"+server.getAddress().getPort()+"/walk",200);
        try{
            assertEquals(3,router.minutes(46.7,23.6,46.8,23.7));assertTrue(request.get().contains("origin"));
            response.set("{\"mode\":\"driving\",\"duration_seconds\":121}");assertNull(router.minutes(46.7,23.6,46.8,23.7));
            response.set("{\"mode\":\"walking\",\"duration_seconds\":-1}");assertNull(router.minutes(46.7,23.6,46.8,23.7));
        }finally{server.stop(0);}
        assertNull(router.minutes(46.7,23.6,46.8,23.7));
        assertNull(new WalkingRouter(JsonMapper.builder().build(),"",200).minutes(46.7,23.6,46.8,23.7));
    }
}
