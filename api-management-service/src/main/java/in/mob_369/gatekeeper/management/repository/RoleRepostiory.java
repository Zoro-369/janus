package in.mob_369.gatekeeper.management.repository;

import in.mob_369.gatekeeper.management.entity.Role;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface RoleRepostiory extends JpaRepository<Role,Long> {
    Optional<Role> findByName(String name);
}
