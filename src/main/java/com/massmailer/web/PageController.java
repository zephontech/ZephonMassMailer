package com.massmailer.web;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class PageController {
    private final MassMailerAccess access;

    PageController(MassMailerAccess access) {
        this.access = access;
    }

    @GetMapping("/")
    String index(Model model) {
        model.addAttribute("login", access.currentActor());
        model.addAttribute("canEdit", access.canEdit());
        return "index";
    }
}

