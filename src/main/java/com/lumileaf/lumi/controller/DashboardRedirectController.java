package com.lumileaf.lumi.controller;

import jakarta.servlet.http.HttpSession;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class DashboardRedirectController {

    @GetMapping("/dashboard")
    public String generalDashboard(HttpSession session) {
        String username = (String) session.getAttribute("username");
        String role = (String) session.getAttribute("role");
        if (username == null) {
            return "redirect:/login";
        }

        if ("admin1".equals(username)) {
            return "redirect:/mobile/waiting_dashboard";
        } else if ("admin2".equals(username)) {
            return "redirect:/mobile/withering_dashboard";
        } else if ("admin3".equals(username)) {
            return "redirect:/mobile/rolling_dashboard";
        } else if ("SUPERADMIN".equals(role) || "Superadmin".equalsIgnoreCase(username)) {
            return "redirect:/superadmin";
        } else if ("QA".equals(role) || "admin".equals(username)) {
            return "redirect:/qa_dashboard";
        }

        return "redirect:/mobile/waiting_dashboard";
    }
}