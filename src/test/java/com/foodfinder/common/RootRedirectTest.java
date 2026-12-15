package com.foodfinder.common;

import com.foodfinder.IntegrationTest;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@IntegrationTest
@AutoConfigureMockMvc
class RootRedirectTest {

    @Autowired MockMvc mvc;

    @Test
    void rootRedirectsToAdminLogin() throws Exception {
        mvc.perform(get("/"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", "/admin/login"));
    }

    @Test
    void publicWebHostRootRedirectsToDailyMenusPreservingHttps() throws Exception {
        mvc.perform(get("/").header("Host", "food.treloc.com"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", "/pranz"));

        mvc.perform(get("/")
                        .header("X-Forwarded-Proto", "https")
                        .header("X-Forwarded-Host", "food.treloc.com"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", "/pranz"));

        mvc.perform(head("/").header("Host", "food.treloc.com"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", "/pranz"));
    }

    @Test
    void publicFaviconAndUiAssetsAreAccessibleWithoutAuth() throws Exception {
        mvc.perform(get("/favicon.ico")).andExpect(status().isOk());
        mvc.perform(get("/favicon.svg")).andExpect(status().isOk());
        mvc.perform(get("/ui/site-chrome.css")).andExpect(status().isOk());
        mvc.perform(get("/ui/site-chrome.js")).andExpect(status().isOk());
    }

    @Test
    void unlistedRoutesFailClosed() throws Exception {
        mvc.perform(get("/unlisted-internal-endpoint"))
                .andExpect(status().is4xxClientError());
        mvc.perform(post("/api/restaurants"))
                .andExpect(status().is4xxClientError());
    }
}
