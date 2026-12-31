package io.cloudweave.tool;

import io.cloudweave.identity.*;
import java.util.*;

import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/admin")
record SubjectsApi(PreviewMembers members) {
    @GetMapping("/quality/subjects")
    public List<PreviewMembers.Subject> subjects(@Caller Actor owner) {
        return members.list(owner);
    }
}
