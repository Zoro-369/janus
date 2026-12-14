package in.mob_369.gatekeeper.management.service;

import in.mob_369.gatekeeper.management.dto.responseDto.HealthResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
@RequiredArgsConstructor
public class HealthService {
    private final JdbcTemplate jdbcTemplate;
    private static final Logger log = LoggerFactory.getLogger(HealthService.class);
    public String getHealth(){
        String databaseStatus = "DOWN";
        try{
            Integer result  = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            if(Integer.valueOf(1).equals(result)){
                databaseStatus = "UP";
            }
        } catch (Exception e) {
            log.warn("MySQL health check failed", e);
        }
        return databaseStatus;
    }
}
