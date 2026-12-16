package com.lumileaf.lumi.repository;

import com.lumileaf.lumi.model.Supplier;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import java.util.List;
import org.springframework.data.repository.query.Param;

@Repository
public interface SupplierRepository extends JpaRepository<Supplier, Long> {

    // Gets all unique section names added by QA
    @Query("SELECT DISTINCT s.section FROM Supplier s WHERE s.section IS NOT NULL")
    List<String> findDistinctSections();

    // Finds all suppliers belonging to a specific section
    List<Supplier> findBySection(String section);
    // Add this line to allow checking for duplicate IDs
    java.util.Optional<com.lumileaf.lumi.model.Supplier> findBySupplierId(String supplierId);
    // Active (non-deleted) supplier only. NULL status counts as active.
    @Query("SELECT s FROM Supplier s WHERE s.supplierId = :supplierId AND (s.status IS NULL OR s.status <> 'DELETED')")
    java.util.Optional<Supplier> findActiveBySupplierId(@Param("supplierId") String supplierId);

    // True if a soft-deleted supplier with this ID exists
    boolean existsBySupplierIdAndStatus(String supplierId, String status);
}