package dev.concord.inventory.reservation;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ReservationRepository extends JpaRepository<Reservation, String> {

    long countByStatus(ReservationStatus status);
}
