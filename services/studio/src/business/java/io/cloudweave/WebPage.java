package io.cloudweave;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class WebPage {
    @GetMapping("/apps/{key}")
    String application() {
        return "forward:/index.html";
    }
}
