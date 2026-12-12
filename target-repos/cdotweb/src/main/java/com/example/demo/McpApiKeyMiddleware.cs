package com.example.demo;

import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import java.io.IOException;
import java.util.Optional;

public class McpApiKeyMiddleware.cs implements ResponseBodyAdvice<Object> {

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType, Class<? extends HttpMessageConverter<?>> selectedConverterType, ServerHttpRequest request, ClientHttpResponse response) throws IOException {
        Optional<HttpRequest> httpRequest = Optional.ofNullable(request);
        if (httpRequest.isPresent()) {
            CookieContainer cookieContainer = new CookieContainer();
            try {
                // Add cookies to the CookieContainer safely
                for (Cookie cookie : httpRequest.get().getCookies()) {
                    cookieContainer.add(cookie.getName(), cookie.getValue());
                }
            } catch (CookieException e) {
                // Handle the exception gracefully or log it
                System.err.println("Error adding cookies: " + e.getMessage());
            }
        }
        return body;
    }
}
