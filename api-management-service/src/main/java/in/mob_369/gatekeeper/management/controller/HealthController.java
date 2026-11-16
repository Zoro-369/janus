package in.mob_369.gatekeeper.management.controller;


import in.mob_369.gatekeeper.management.dto.responseDto.HealthResponse;
import in.mob_369.gatekeeper.management.service.HealthService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/health")
public class HealthController {

    public final HealthService healthService;

    public HealthController(HealthService healthService) {
        this.healthService = healthService;
    }

    @GetMapping
    public ResponseEntity<HealthResponse> health(){
        String dbStatus = healthService.getHealth();
        return ResponseEntity.ok(new HealthResponse("UP", dbStatus, java.time.LocalDateTime.now()));
    }
}
