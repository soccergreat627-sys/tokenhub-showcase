package com.tokenhub.packs;

import com.tokenhub.common.AuthContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.math.BigDecimal;
import java.util.*;

@RestController
@RequiredArgsConstructor
public class PackController {
    private final PackService packs;

    public record Sale(@NotBlank @Size(max=60) String title,
                       @NotNull @Positive @Digits(integer=6,fraction=6) BigDecimal credit,
                       @Min(1) @Max(100000) int stock,
                       @Min(0) @Max(604800) int delaySeconds,
                       @Min(1) @Max(604800) int durationSeconds) {}

    @PostMapping("/api/admin/packs")
    public void launch(@Valid @RequestBody Sale s) {
        packs.launch(s.title(),s.credit(),s.stock(),s.delaySeconds(),s.durationSeconds());
    }

    @GetMapping("/api/admin/packs")
    public List<Map<String,Object>> audit() { return packs.audit(); }

    @GetMapping("/api/me/packs")
    public List<Map<String,Object>> list() { return packs.list(AuthContext.currentUserId()); }

    @PostMapping("/api/me/packs/{sale}/claim")
    public Map<String,String> claim(@PathVariable long sale) {
        long user=AuthContext.currentUserId();
        var pass=packs.admit(sale,user);
        String id;
        try {
            id=packs.claim(sale,user);
        } catch (RuntimeException failure) {
            packs.finish(pass, failure instanceof PackService.PreviousWinner
                    ? PackService.Outcome.DUPLICATE : PackService.Outcome.FAILED);
            throw failure;
        }
        packs.finish(pass, PackService.Outcome.COMMITTED);
        return Map.of("orderId",id);
    }
}
