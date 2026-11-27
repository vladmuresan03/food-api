package com.foodfinder.journal;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.*;

class JournalImageTest {
    @Test void reencodingStripsMetadata() throws Exception {
        byte[] plain = Base64.getDecoder().decode(JournalApiTest.jpeg());
        byte[] comment = "private GPS coordinates".getBytes(StandardCharsets.UTF_8);
        var bytes = new java.io.ByteArrayOutputStream();
        bytes.write(plain, 0, 2);
        bytes.write(new byte[]{(byte)0xff, (byte)0xfe, 0, (byte)(comment.length+2)});
        bytes.write(comment);
        bytes.write(plain, 2, plain.length-2);
        var prepared = JournalImage.prepare(Base64.getEncoder().encodeToString(bytes.toByteArray()));
        assertThat(new String(prepared.bytes(), StandardCharsets.ISO_8859_1)).doesNotContain("private GPS");
        assertThat(prepared.width()).isEqualTo(24);
        assertThat(prepared.originalHash()).isNotEqualTo(prepared.storedHash());
    }
    @Test void rejectsHugePixelHeadersBeforeDecoding() throws Exception {
        byte[] bytes = Base64.getDecoder().decode(JournalApiTest.jpeg());
        boolean found = false;
        for (int i=0; i<bytes.length-9; i++) {
            if ((bytes[i]&255)==255 && (bytes[i+1]&255)==192) {
                bytes[i+5]=127; bytes[i+6]=(byte)255;
                bytes[i+7]=127; bytes[i+8]=(byte)255;
                found = true;
                break;
            }
        }
        assertThat(found).isTrue();
        assertThatThrownBy(() -> JournalImage.prepare(Base64.getEncoder().encodeToString(bytes)))
                .isInstanceOfSatisfying(JournalException.class, e -> assertThat(e.status()).isEqualTo(413));
    }

    @Test void rejectsUnknownLengthBodiesBeforeJsonDeserialization() throws Exception {
        var request = new MockHttpServletRequest() {
            @Override public long getContentLengthLong() { return -1; }
        };
        request.setMethod("POST");
        request.setServletPath("/api/journal/contributions");
        request.setRequestURI("/api/journal/contributions");
        request.addHeader("Authorization", JournalApiTest.TOKEN);
        request.setContent(new byte[JournalUploadLimitFilter.MAX_BODY+1]);
        var response = new MockHttpServletResponse();
        new JournalUploadLimitFilter(true).doFilter(request, response,
                (req, res) -> fail("Oversized body must not reach controller"));
        assertThat(response.getStatus()).isEqualTo(413);
    }
    @Test void uploadsDisabledFailBeforeReadingBody() throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/journal/contributions");
        request.setServletPath("/api/journal/contributions");
        var response = new MockHttpServletResponse();
        new JournalUploadLimitFilter(false).doFilter(request, response,
                (req, res) -> fail("Disabled upload must not reach controller"));
        assertThat(response.getStatus()).isEqualTo(503);
    }
}
