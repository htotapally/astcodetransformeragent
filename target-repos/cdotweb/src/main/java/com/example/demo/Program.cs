package com.example.demo;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.HashMap;
import java.util.stream.Collectors;

public class Program.cs {

    public static void main(String[] args) {
        // Example usage of the updateCookieContainer method
        List<Map<String, String>> cookies = List.of(Map.of("name", ".AspNetCore.SessionId", "value", "1234567890"), Map.of("name", "username", "value", "john.doe"));
        List<Map<String, String>> filteredCookies = updateCookieContainer(cookies);
        for (Map<String, String> cookie : filteredCookies) {
            System.out.println(cookie);
        }
    }

    public static List<Map<String, String>> updateCookieContainer(List<Map<String, String>> cookies) {
        return cookies.stream().filter(cookie -> !cookie.get("name").startsWith(".AspNetCore.")).map(cookie -> {
            Map<String, String> updatedCookie = new HashMap<>(cookie);
            String value = updatedCookie.get("value");
            if (value != null) {
                try {
                    updatedCookie.put("value", URLEncoder.encode(value, StandardCharsets.UTF_8));
                } catch (Exception e) {
                    updatedCookie.put("value", "");
                }
            }
            return updatedCookie;
        }).collect(Collectors.toList());
    }
}
