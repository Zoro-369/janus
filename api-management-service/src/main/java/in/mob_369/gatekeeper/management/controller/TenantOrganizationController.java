package in.mob_369.gatekeeper.management.controller;


import in.mob_369.gatekeeper.management.dto.requestDto.TenantOrganizationRequest;
import in.mob_369.gatekeeper.management.dto.responseDto.OrganizationResponse;
import in.mob_369.gatekeeper.management.service.OrganizationService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/tenant/organization")
public class TenantOrganizationController {
    private final OrganizationService organizationService;

    public TenantOrganizationController(OrganizationService organizationService) {
        this.organizationService = organizationService;
    }

    // 1. Get Organization Details
    @GetMapping
    public ResponseEntity<OrganizationResponse> getOwnOrganization(){
        return ResponseEntity.ok(organizationService.getOwnOrganization());
    }

    // 2. Update own organzation details (name only)
    @PutMapping
    public ResponseEntity<OrganizationResponse> updateOwnOrganization(
            @Valid @RequestBody TenantOrganizationRequest request
    ){
        return ResponseEntity.ok(organizationService.updateOwnOrganization(request));
    }
}
