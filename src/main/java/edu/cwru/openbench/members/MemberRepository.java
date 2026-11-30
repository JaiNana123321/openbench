package edu.cwru.openbench.members;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

interface MemberRepository extends JpaRepository<Member, Long> {

    Optional<Member> findByUsername(String username);

    @Query("select m.id from Member m where m.active order by m.id")
    List<Long> findActiveIds();

    @Query("select m.id from Member m where m.active and m.username in :usernames order by m.id")
    List<Long> findActiveIdsByUsernameIn(Collection<String> usernames);

    long countByTeamIdAndActiveTrue(Long teamId);

    boolean existsByUsername(String username);

    boolean existsByEmailIgnoreCase(String email);

    Page<Member> findByTeamId(Long teamId, Pageable page);

    /** The active Members outside the Team, by name. */
    List<Member> findByActiveTrueAndTeamIdNotOrderByName(Long teamId);
}
