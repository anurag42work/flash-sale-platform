package com.flashsale.order.order;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderRepository extends JpaRepository<Order, UUID> {

    // Filters by owner in SQL, so another user's order is simply "not found".
    Optional<Order> findByIdAndUserId(UUID id, UUID userId);

    // Served by idx_orders_user_id_created_at (V7, incident 007): page and count read only this user's entries.
    // Loads only the orders: a fetch join here would make Hibernate page in memory (incident 006).
    Page<Order> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable pageable);

    // Incident 006: the items of a whole page in one query. Called after the page query, in the same transaction:
    // the orders are already in the persistence context, so Hibernate fills their item collections.
    @Query("select distinct o from Order o left join fetch o.items where o.id in :ids")
    List<Order> fetchItems(@Param("ids") Collection<UUID> ids);
}
