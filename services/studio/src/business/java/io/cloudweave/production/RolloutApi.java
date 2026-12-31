package io.cloudweave.production;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.CRC32;

@RestController
@RequestMapping("/admin/rollouts/{key}")
record RolloutApi(Rollouts rollouts) {
    @GetMapping
    Rollouts.View read(@Caller Actor a, @PathVariable String key) {
        return rollouts.view(a, key);
    }

    @PutMapping
    Rollouts.View update(
            @Caller Actor a, @PathVariable String key, @Valid @RequestBody Rollouts.Change c) {
        return rollouts.change(a, key, c);
    }
}
