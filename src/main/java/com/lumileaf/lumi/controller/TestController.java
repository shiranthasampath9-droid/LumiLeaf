package com.lumileaf.lumi.controller;

import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestTemplate;

@RestController
public class TestController {

    @GetMapping("/test-fetch")
    public ResponseEntity<String> fetchFromFreeSite(HttpSession session) {
        if (!"SUPERADMIN".equals(session.getAttribute("role"))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Forbidden");
        }
        RestTemplate restTemplate = new RestTemplate();
        String freeApiUrl = "https://jsonplaceholder.typicode.com/posts/1";

        // This goes to the internet and grabs the fake data
        String fetchedData = restTemplate.getForObject(freeApiUrl, String.class);

        return ResponseEntity.ok("Success! Here is the data from the internet: " + fetchedData);
    }
}