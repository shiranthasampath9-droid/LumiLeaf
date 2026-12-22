package com.lumileaf.lumi.controller;

import com.lumileaf.lumi.model.Blending;
import com.lumileaf.lumi.model.BlendBalance;
import com.lumileaf.lumi.model.ProductionBatch;
import com.lumileaf.lumi.model.StockProduction;
import com.lumileaf.lumi.repository.BlendBalanceRepository;
import com.lumileaf.lumi.repository.BlendingRepository;
import com.lumileaf.lumi.repository.ProductionBatchRepository;
import com.lumileaf.lumi.repository.StockProductionRepository;
import com.lumileaf.qrcode.QRGenerator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;
import jakarta.servlet.http.HttpSession;
import org.springframework.web.util.UriUtils;
import com.lumileaf.lumi.service.ContributionService;
import org.springframework.http.ResponseEntity;
import com.lumileaf.lumi.model.FarmerContribution;
import org.springframework.beans.factory.annotation.Value;
import com.lumileaf.lumi.model.Buyer;
import com.lumileaf.lumi.repository.BuyerRepository;
import com.lumileaf.lumi.model.GradeTransaction;
import com.lumileaf.lumi.repository.GradeTransactionRepository;
import com.lumileaf.lumi.model.Admin;
import com.lumileaf.lumi.repository.AdminRepository;
import com.lumileaf.lumi.service.PermissionService;
import com.lumileaf.lumi.util.BatchIdUtils;


@Controller
public class BlendingController {
    @Value("${app.base-url}")
    private String baseUrl;

    @Autowired private BlendingRepository blendingRepo;
    @Autowired private ProductionBatchRepository productionRepo;
    @Autowired private BlendBalanceRepository blendBalanceRepo;
    @Autowired private ContributionService contributionService;
    @Autowired private BuyerRepository buyerRepo;
    @Autowired private GradeTransactionRepository txRepo;
    @Autowired private AdminRepository adminRepo;
    @Autowired private PermissionService permissionService;
    private Map<String, List<Blending>> buildGroupedBlends() {
        return blendingRepo.findAll().stream()
                .collect(Collectors.groupingBy(Blending::getInvoiceNumber));
    }
    // ── FIX (BlendingController #6): Was missing entirely. Without this, Blending had
    // no way to see grades that had moved into Stock Production — the moment a batch
    // was consolidated (status → CONSOLIDATED), its tea became permanently invisible
    // to Blending, contradicting the requirement that Blending must be able to trace
    // through Stock Production lots.
    @Autowired private StockProductionRepository stockProductionRepo;

    @GetMapping("/blending")
    public String viewBlendingManagement(Model model, HttpSession session) {
        if (session.getAttribute("role") == null) return "redirect:/login";

        List<Blending> allBlends = blendingRepo.findAll();

        // Group by Invoice Number
        Map<String, List<Blending>> groupedBlends = allBlends.stream()
                .collect(Collectors.groupingBy(Blending::getInvoiceNumber));

        model.addAttribute("groupedBlends", groupedBlends);
        model.addAttribute("newBlend", new Blending());
        model.addAttribute("buyers", buyerRepo.findAll());

        return "blending";
    }


    // --- NEW: RECIPE PRE-FLIGHT STOCK CHECKER ---
    @GetMapping("/blending/api/stock-summary")
    @ResponseBody
    public ResponseEntity<Map<String, Double>> getStockSummary(HttpSession session) {
        if (session.getAttribute("username") == null) {
            return ResponseEntity.status(401).build();
        }
        String[] allGrades = {"OP1", "OPA", "BOP1", "PEKOE", "BOP", "BOPF", "EB", "FFSP", "FFEXS", "BOP1A", "DUST", "BM", "BP", "REFUSE", "GT BOPF", "GT OP", "GT OPA"};
        Map<String, Double> summary = new HashMap<>();
        List<Blending> allBlends = blendingRepo.findAll();

        for (String g : allGrades) {
            boolean isGtGrade = g.startsWith("GT ");
            double prodStock = productionRepo.findAll().stream()
                    .filter(b -> "APPROVED".equals(b.getStatus()))
                    .filter(b -> isGtGrade == (BatchIdUtils.isGreenTea(b.getLotNumber()) || BatchIdUtils.isGreenTea(b.getProductionId())))
                    .mapToDouble(b -> getStockForGrade(b, g)).sum();

            double stockProdStock = stockProductionRepo.findAll().stream()
                    .filter(sp -> "APPROVED".equals(sp.getStatus()))
                    .filter(sp -> isGtGrade == BatchIdUtils.isGreenTea(sp.getLotNumber()))
                    .mapToDouble(sp -> applyTransactionAdjustments(sp, g)).sum();

            double remnantStock = blendBalanceRepo.findAll().stream()
                    .mapToDouble(b -> getGradeValueFromBalance(b, g)).sum();

            double usedQty = allBlends.stream()
                    .filter(b -> isSameGrade(g, b.getGrade()))
                    .filter(b -> !b.isStockDeducted() && "APPROVED".equals(b.getStatus()))
                    .mapToDouble(b -> b.getQuantity() != null ? b.getQuantity() : 0.0).sum();

            double available = Math.round((prodStock + stockProdStock + remnantStock - usedQty) * 100.0) / 100.0;
            summary.put(g, Math.max(0.0, available));
        }
        return ResponseEntity.ok(summary);
    }private double applyTransactionAdjustments(StockProduction sp, String grade) {
        double amount = getStockForGrade(sp, grade);
        if (sp.getLotNumber() == null) return amount;

        for (GradeTransaction tx : txRepo.findAll()) {
            if (!sp.getLotNumber().equals(tx.getSourceLotNumber())) continue;

            if (tx.getSourceGrade() != null && isSameGrade(grade, tx.getSourceGrade())) {
                amount -= (tx.getSourceQty() != null ? tx.getSourceQty() : 0.0);
            }
            Double targetVal = switch (normalizeGradeKey(grade)) {
                case "OP1" -> tx.getOp1();
                case "OPA" -> tx.getOpa();
                case "BOP1" -> tx.getBop1();
                case "PEKOE" -> tx.getPekoe();
                case "BOP" -> tx.getBop();
                case "BOPF" -> tx.getBopf();
                case "EB" -> tx.getEb();
                case "FFSP" -> tx.getFfsp();
                case "FFEXS" -> tx.getFfexs();
                case "BOP1A" -> tx.getBop1A();
                case "DUST" -> tx.getDust();
                case "BM" -> tx.getBm();
                case "BP" -> tx.getBp();
                case "REFUSE" -> tx.getRefusedTea();
                case "GT BOPF" -> tx.getGtBopf();
                case "GT OP" -> tx.getGtOp();
                case "GT OPA" -> tx.getGtOpa();
                default -> null;
            };
            amount += (targetVal != null) ? targetVal : 0.0;
        }
        return amount;
    }

    private String normalizeGradeKey(String grade) {
        if (grade == null) return "";
        String g = grade.trim().toUpperCase();
        return "REFUSEDTEA".equals(g) ? "REFUSE" : g;
    }

    private boolean isSameGrade(String a, String b) {
        return normalizeGradeKey(a).equals(normalizeGradeKey(b));
    }

    private double getUsedApprovedQty(String sourceRef, String grade, boolean isRemnant, Long excludeBlendId) {
        if (sourceRef == null || grade == null) return 0.0;
        String normGrade = normalizeGradeKey(grade);
        double used = isRemnant
                ? Optional.ofNullable(blendingRepo.sumQuantityByBatchAndGrade(sourceRef, normGrade)).orElse(0.0)
                : Optional.ofNullable(blendingRepo.sumUndeductedApprovedQuantityByBatchAndGrade(sourceRef, normGrade)).orElse(0.0);
        if ("REFUSE".equals(normGrade)) {
            used += isRemnant
                    ? Optional.ofNullable(blendingRepo.sumQuantityByBatchAndGrade(sourceRef, "REFUSEDTEA")).orElse(0.0)
                    : Optional.ofNullable(blendingRepo.sumUndeductedApprovedQuantityByBatchAndGrade(sourceRef, "REFUSEDTEA")).orElse(0.0);
        }
        if (excludeBlendId != null) {
            Optional<Blending> existingOpt = blendingRepo.findById(excludeBlendId);
            if (existingOpt.isPresent()) {
                Blending existing = existingOpt.get();
                if (sourceRef.equals(existing.getBatchNumber())
                        && isSameGrade(normGrade, existing.getGrade())
                        && existing.getQuantity() != null) {
                    if (existing.isStockDeducted()) {
                        used -= existing.getQuantity();
                    } else if ("APPROVED".equalsIgnoreCase(existing.getStatus())) {
                        used = Math.max(0.0, used - existing.getQuantity());
                    }
                }
            }
        }
        return used;
    }

    private Optional<Double> computeAvailableStockForSource(String sourceRef, String grade, boolean isRemnant, Long excludeBlendId) {
        if (sourceRef == null || sourceRef.isBlank() || grade == null || grade.isBlank()) {
            return Optional.empty();
        }
        if (isRemnant) {
            Optional<BlendBalance> balanceOpt = blendBalanceRepo.findByBlendId(sourceRef);
            if (balanceOpt.isEmpty()) return Optional.empty();
            double originalQty = getGradeValueFromBalance(balanceOpt.get(), grade);
            double usedAlready = getUsedApprovedQty(sourceRef, grade, true, excludeBlendId);
            return Optional.of(originalQty - usedAlready);
        }

        boolean isGtGrade = normalizeGradeKey(grade).startsWith("GT ");
        List<ProductionBatch> approvedBatches = productionRepo.findAllByLotNumber(sourceRef).stream()
                .filter(b -> "APPROVED".equals(b.getStatus()))
                .filter(b -> isGtGrade == (BatchIdUtils.isGreenTea(b.getLotNumber()) || BatchIdUtils.isGreenTea(b.getProductionId())))
                .collect(Collectors.toList());
        Optional<StockProduction> stockOpt = stockProductionRepo.findByLotNumber(sourceRef)
                .filter(sp -> "APPROVED".equals(sp.getStatus()))
                .filter(sp -> isGtGrade == BatchIdUtils.isGreenTea(sp.getLotNumber()));

        if (approvedBatches.isEmpty() && stockOpt.isEmpty()) {
            return Optional.empty();
        }

        double originalQty = approvedBatches.stream()
                .mapToDouble(b -> getStockForGrade(b, grade))
                .sum();
        if (stockOpt.isPresent()) {
            originalQty += applyTransactionAdjustments(stockOpt.get(), grade);
        }
        double usedQty = getUsedApprovedQty(sourceRef, grade, false, excludeBlendId);
        return Optional.of(originalQty - usedQty);
    }
    @GetMapping("/api/blending/{id}/contributions")
    @ResponseBody
    public ResponseEntity<?> getBlendLineContributions(@PathVariable Long id) {
        Blending line = blendingRepo.findById(id).orElse(null);
        if (line == null) {
            return ResponseEntity.notFound().build();
        }

        if ("FROM-REMNANTS".equals(line.getBatchNumber())) {
            return ResponseEntity.ok(Map.of(
                    "applicable", false,
                    "reason", "Sourced from remnants — original farmer contribution is not tracked past this point.",
                    "contributions", List.of()
            ));
        }

        List<ProductionBatch> sourceBatches = contributionService.resolveLotNumberToBatches(line.getBatchNumber());
        List<FarmerContribution> lotContributions = contributionService.getLotContributionsByActualMadeTea(sourceBatches);

        double lineQty = line.getQuantity() != null ? line.getQuantity() : 0.0;
        List<Map<String, Object>> scaled = new ArrayList<>();
        for (FarmerContribution fc : lotContributions) {
            double allocatedKg = Math.round((fc.getPercent() / 100.0) * lineQty * 100.0) / 100.0;
            scaled.add(Map.of(
                    "supplierId", fc.getSupplierId(),
                    "supplierName", fc.getSupplierName(),
                    "percent", fc.getPercent(),
                    "allocatedKg", allocatedKg
            ));
        }

        return ResponseEntity.ok(Map.of(
                "applicable", true,
                "sourceLot", line.getBatchNumber(),
                "lineQuantity", lineQty,
                "contributions", scaled
        ));
    }
    @GetMapping("/blending/addGrade/{invoiceNumber}")
    public String addGradeToInvoice(@PathVariable String invoiceNumber, HttpSession session, Model model) {
        if (session.getAttribute("username") == null) return "redirect:/login";
        Map<String, List<Blending>> groupedBlends = buildGroupedBlends();

        List<Blending> invoiceLines = groupedBlends.get(invoiceNumber);
        if (invoiceLines == null || invoiceLines.isEmpty()) {
            return "redirect:/blending";
        }

        Blending template = invoiceLines.get(0);
        Blending newLine = new Blending();
        newLine.setInvoiceNumber(template.getInvoiceNumber());
        newLine.setBuyerInfo(template.getBuyerInfo());
        newLine.setProductName(template.getProductName());
        newLine.setTargetTotalWeight(template.getTargetTotalWeight());
        newLine.setFinishedGoodNumber(template.getFinishedGoodNumber());
        newLine.setManufactureDate(template.getManufactureDate());
        newLine.setExpireDate(template.getExpireDate());
        newLine.setStatus("PENDING");

        model.addAttribute("groupedBlends", groupedBlends);
        model.addAttribute("newBlend", newLine);
        model.addAttribute("lockInvoice", true);
        model.addAttribute("buyers", buyerRepo.findAll());   // ADD THIS LINE
        return "blending";
    }

    @GetMapping("/blending/data/{grade}")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> getGradeData(@PathVariable String grade, HttpSession session) {
        if (session.getAttribute("username") == null) {
            return ResponseEntity.status(401).build();
        }
        Map<String, Object> data = new HashMap<>();
        String upperGrade = normalizeGradeKey(grade);
        boolean isGtGrade = upperGrade.startsWith("GT ");

        Map<String, Double> rawByLot = new LinkedHashMap<>();
        for (ProductionBatch batch : productionRepo.findAll()) {
            if (!"APPROVED".equals(batch.getStatus()) || batch.getLotNumber() == null) continue;
            boolean batchIsGt = BatchIdUtils.isGreenTea(batch.getLotNumber()) || BatchIdUtils.isGreenTea(batch.getProductionId());
            if (isGtGrade != batchIsGt) continue;
            double qty = getStockForGrade(batch, upperGrade);
            if (qty > 0) {
                rawByLot.merge(batch.getLotNumber(), qty, Double::sum);
            }
        }

        List<StockProduction> relevantStockLots = stockProductionRepo.findAll().stream()
                .filter(sp -> "APPROVED".equals(sp.getStatus()))
                .filter(sp -> sp.getLotNumber() != null && isGtGrade == BatchIdUtils.isGreenTea(sp.getLotNumber()))
                .filter(sp -> applyTransactionAdjustments(sp, upperGrade) > 0)
                .collect(Collectors.toList());

        for (StockProduction sp : relevantStockLots) {
            rawByLot.merge(sp.getLotNumber(), applyTransactionAdjustments(sp, upperGrade), Double::sum);
        }

        Map<String, Double> batchStock = new HashMap<>();
        for (Map.Entry<String, Double> entry : rawByLot.entrySet()) {
            String lot = entry.getKey();
            double remaining = entry.getValue() - getUsedApprovedQty(lot, upperGrade, false, null);
            if (remaining > 0) {
                batchStock.put(lot, round(remaining));
            }
        }

        List<BlendBalance> allBalances = blendBalanceRepo.findAll();
        Map<String, Double> remnantBalances = new HashMap<>();

        for (BlendBalance b : allBalances) {
            double original = getGradeValueFromBalance(b, upperGrade);
            double remaining = round(original - getUsedApprovedQty(b.getBlendId(), upperGrade, true, null));

            if (remaining > 0) {
                remnantBalances.put(b.getBlendId(), remaining);
            }
        }

        data.put("batchStock", batchStock);
        data.put("remnantBalances", remnantBalances);
        return ResponseEntity.ok(data);
    }

    @PostMapping("/blending/save")
    @Transactional
    public String saveBlending(@ModelAttribute("newBlend") Blending blending, HttpSession session, RedirectAttributes ra) {
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_MAKE_BLENDING")) {
            ra.addFlashAttribute("error", "You don't have permission to make blending entries.");
            return "redirect:/blending";
        }
        if (blending.getGrade() != null) blending.setGrade(blending.getGrade().trim().toUpperCase());

        if (blending.getQuantity() == null || blending.getQuantity() <= 0) {
            ra.addFlashAttribute("error", "Quantity must be greater than 0 kg.");
            return "redirect:/blending";
        }

        if (blending.getManufactureDate() != null && blending.getExpireDate() != null
                && blending.getExpireDate().isBefore(blending.getManufactureDate())) {
            ra.addFlashAttribute("error", "Expire date cannot be earlier than Manufacture date.");
            return "redirect:/blending";
        }

        // ✅ FIX Issue 2: Check for duplicate FG number across all invoices
        List<Blending> matchingFG = blendingRepo.findAllByFinishedGoodNumber(blending.getFinishedGoodNumber());
        boolean conflictsWithOtherInvoice = matchingFG.stream()
                .anyMatch(b -> !b.getInvoiceNumber().equals(blending.getInvoiceNumber()));
        if (conflictsWithOtherInvoice) {
            ra.addFlashAttribute("error", "Error: Finished Good Number '" + blending.getFinishedGoodNumber()
                    + "' is already used by another invoice. FG numbers must be unique across invoices.");
            return "redirect:/blending";
        }

        boolean isRemnantSource = "FROM-REMNANTS".equals(blending.getBatchNumber()) ||
                (blending.getBlendingNumber() != null && !blending.getBlendingNumber().isBlank());

        String sourceRef = isRemnantSource ? blending.getBlendingNumber() : blending.getBatchNumber();
        Optional<Double> availableOpt = computeAvailableStockForSource(sourceRef, blending.getGrade(), isRemnantSource, blending.getId());
        if (availableOpt.isEmpty()) {
            String kind = isRemnantSource ? "Remnant Reference" : "Approved Source Batch";
            ra.addFlashAttribute("error", "Error: " + kind + " '" + sourceRef + "' was not found or is not approved.");
            return "redirect:/blending";
        }

        double availableNow = availableOpt.get();
        if (blending.getQuantity() > availableNow) {
            ra.addFlashAttribute("error", "Insufficient Stock! '" + sourceRef + "' only has "
                    + round(Math.max(0.0, availableNow)) + "kg of " + blending.getGrade() + " left.");
            return "redirect:/blending";
        }

        if (blending.getStatus() == null || blending.getStatus().isBlank()) {
            blending.setStatus("PENDING");
        }

        List<Blending> sameInvoiceLines = List.of();
        if ("APPROVED".equals(blending.getStatus())) {
            sameInvoiceLines = blendingRepo.findByInvoiceNumber(blending.getInvoiceNumber());
            Map<String, Double> requiredBySourceAndGrade = new LinkedHashMap<>();
            Map<String, Boolean> remnantFlags = new HashMap<>();

            String currentKey = sourceRef + "||" + normalizeGradeKey(blending.getGrade());
            requiredBySourceAndGrade.put(currentKey, blending.getQuantity());
            remnantFlags.put(currentKey, isRemnantSource);

            for (Blending line : sameInvoiceLines) {
                if (blending.getId() != null && blending.getId().equals(line.getId())) continue;
                if ("PENDING".equals(line.getStatus()) && !line.isStockDeducted()) {
                    boolean lineRemnant = line.getBlendingNumber() != null && !line.getBlendingNumber().isBlank();
                    String key = line.getBatchNumber() + "||" + normalizeGradeKey(line.getGrade());
                    requiredBySourceAndGrade.merge(key, line.getQuantity() != null ? line.getQuantity() : 0.0, Double::sum);
                    remnantFlags.putIfAbsent(key, lineRemnant);
                }
            }

            for (Map.Entry<String, Double> req : requiredBySourceAndGrade.entrySet()) {
                String[] parts = req.getKey().split("\\|\\|", 2);
                String src = parts[0];
                String grd = parts[1];
                boolean rem = Boolean.TRUE.equals(remnantFlags.get(req.getKey()));
                Optional<Double> availOpt = computeAvailableStockForSource(src, grd, rem, blending.getId());
                if (availOpt.isEmpty() || req.getValue() > availOpt.get()) {
                    double avail = availOpt.map(v -> round(Math.max(0.0, v))).orElse(0.0);
                    ra.addFlashAttribute("error", "Cannot close invoice: total requested for '" + src + "' (" + grd
                            + ") is " + round(req.getValue()) + "kg, but only " + avail + "kg is available.");
                    return "redirect:/blending";
                }
            }
        }

        if (isRemnantSource) {
            blending.setBatchNumber(sourceRef);
            blending.setStockDeducted(false);
        } else {
            if (blending.getId() != null) {
                blendingRepo.findById(blending.getId()).ifPresent(existing -> {
                    if (existing.isStockDeducted() && existing.getQuantity() != null && existing.getQuantity() > 0) {
                        adjustStockProductionGrade(existing.getBatchNumber(), existing.getGrade(), existing.getQuantity());
                    }
                });
            }
            boolean deducted = adjustStockProductionGrade(sourceRef, blending.getGrade(), -blending.getQuantity());
            blending.setStockDeducted(deducted);
        }

        if ("APPROVED".equals(blending.getStatus())) {
            blendingRepo.save(blending);
            for (Blending line : sameInvoiceLines) {
                if (blending.getId() != null && blending.getId().equals(line.getId())) continue;
                if ("PENDING".equals(line.getStatus())) {
                    line.setStatus("APPROVED");
                    blendingRepo.save(line);
                }
            }
        } else {
            blendingRepo.save(blending);
        }

        ra.addFlashAttribute("success", "Blending recorded. Inventory updated.");
        return "redirect:/blending";
    }
    private double getGradeValueFromBalance(BlendBalance balance, String grade) {
        if (balance == null || grade == null) return 0.0;
        Double value = switch (grade.toUpperCase()) {
            case "OP1"    -> balance.getOp1();
            case "OPA"    -> balance.getOpa();
            case "BOP1"   -> balance.getBop1();
            case "PEKOE"  -> balance.getPekoe();
            case "BOP"    -> balance.getBop();
            case "BOPF"   -> balance.getBopf();
            case "EB"     -> balance.getEb();
            case "FFSP"   -> balance.getFfsp();
            case "FFEXS"  -> balance.getFfexs();
            case "BOP1A"  -> balance.getBop1A();
            case "DUST"   -> balance.getDust();
            case "BM"     -> balance.getBm();
            case "BP"     -> balance.getBp();
            case "REFUSE", "REFUSEDTEA" -> balance.getRefusedTea();
            case "GT BOPF" -> balance.getGtBopf();
            case "GT OP" -> balance.getGtOp();
            case "GT OPA" -> balance.getGtOpa();
            default -> 0.0;
        };
        return (value != null) ? value : 0.0;
    }

    private double getStockForGrade(ProductionBatch batch, String grade) {
        if (batch == null || grade == null) return 0.0;
        Double value = switch (grade.toUpperCase()) {
            case "OP1" -> batch.getOp1();
            case "OPA" -> batch.getOpa();
            case "BOP1" -> batch.getBop1();
            case "PEKOE" -> batch.getPekoe();
            case "BOP" -> batch.getBop();
            case "BOPF" -> batch.getBopf();
            case "EB" -> batch.getEb();
            case "FFSP" -> batch.getFfsp();
            case "FFEXS" -> batch.getFfexs();
            case "BOP1A" -> batch.getBop1A();
            case "DUST" -> batch.getDust();
            case "BM" -> batch.getBm();
            case "BP" -> batch.getBp();
            case "REFUSE", "REFUSEDTEA" -> batch.getRefusedTea();
            case "GT BOPF" -> batch.getBopf();
            case "GT OP" -> batch.getOp();
            case "GT OPA" -> batch.getOpa();
            default -> 0.0;
        };
        return (value != null) ? value : 0.0;
    }

    // ── FIX (BlendingController #6): new overload mirroring getStockForGrade(ProductionBatch, String)
    // above, but for StockProduction lots — same switch structure, same grade key set.
    private double getStockForGrade(StockProduction sp, String grade) {
        if (sp == null || grade == null) return 0.0;
        Double value = switch (grade.toUpperCase()) {
            case "OP1" -> sp.getOp1();
            case "OPA" -> sp.getOpa();
            case "BOP1" -> sp.getBop1();
            case "PEKOE" -> sp.getPekoe();
            case "BOP" -> sp.getBop();
            case "BOPF" -> sp.getBopf();
            case "EB" -> sp.getEb();
            case "FFSP" -> sp.getFfsp();
            case "FFEXS" -> sp.getFfexs();
            case "BOP1A" -> sp.getBop1A();
            case "DUST" -> sp.getDust();
            case "BM" -> sp.getBm();
            case "BP" -> sp.getBp();
            case "REFUSE", "REFUSEDTEA" -> sp.getRefusedTea();
            case "GT BOPF" -> sp.getBopf();
            case "GT OP" -> sp.getOp();
            case "GT OPA" -> sp.getOpa();
            default -> 0.0;
        };
        return (value != null) ? value : 0.0;
    }

    private boolean adjustStockProductionGrade(String lotNumber, String grade, double delta) {
        if (lotNumber == null || lotNumber.isBlank() || grade == null || grade.isBlank() || delta == 0.0) {
            return false;
        }
        Optional<StockProduction> spOpt = stockProductionRepo.findByLotNumber(lotNumber);
        if (spOpt.isEmpty()) {
            return false;
        }
        StockProduction sp = spOpt.get();
        String norm = normalizeGradeKey(grade);
        switch (norm) {
            case "OP1" -> sp.setOp1(Math.max(0.0, round((sp.getOp1() != null ? sp.getOp1() : 0.0) + delta)));
            case "OPA", "GT OPA" -> sp.setOpa(Math.max(0.0, round((sp.getOpa() != null ? sp.getOpa() : 0.0) + delta)));
            case "BOP1" -> sp.setBop1(Math.max(0.0, round((sp.getBop1() != null ? sp.getBop1() : 0.0) + delta)));
            case "PEKOE" -> sp.setPekoe(Math.max(0.0, round((sp.getPekoe() != null ? sp.getPekoe() : 0.0) + delta)));
            case "BOP" -> sp.setBop(Math.max(0.0, round((sp.getBop() != null ? sp.getBop() : 0.0) + delta)));
            case "BOPF", "GT BOPF" -> sp.setBopf(Math.max(0.0, round((sp.getBopf() != null ? sp.getBopf() : 0.0) + delta)));
            case "GT OP", "OP" -> sp.setOp(Math.max(0.0, round((sp.getOp() != null ? sp.getOp() : 0.0) + delta)));
            case "EB" -> sp.setEb(Math.max(0.0, round((sp.getEb() != null ? sp.getEb() : 0.0) + delta)));
            case "FFSP" -> sp.setFfsp(Math.max(0.0, round((sp.getFfsp() != null ? sp.getFfsp() : 0.0) + delta)));
            case "FFEXS" -> sp.setFfexs(Math.max(0.0, round((sp.getFfexs() != null ? sp.getFfexs() : 0.0) + delta)));
            case "BOP1A" -> sp.setBop1A(Math.max(0.0, round((sp.getBop1A() != null ? sp.getBop1A() : 0.0) + delta)));
            case "DUST" -> sp.setDust(Math.max(0.0, round((sp.getDust() != null ? sp.getDust() : 0.0) + delta)));
            case "BM" -> sp.setBm(Math.max(0.0, round((sp.getBm() != null ? sp.getBm() : 0.0) + delta)));
            case "BP" -> sp.setBp(Math.max(0.0, round((sp.getBp() != null ? sp.getBp() : 0.0) + delta)));
            case "REFUSE", "REFUSEDTEA" -> sp.setRefusedTea(Math.max(0.0, round((sp.getRefusedTea() != null ? sp.getRefusedTea() : 0.0) + delta)));
            default -> { return false; }
        }
        sp.setTotal(Math.max(0.0, round((sp.getTotal() != null ? sp.getTotal() : 0.0) + delta)));
        stockProductionRepo.save(sp);
        return true;
    }

    private double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    @PostMapping("/blending/updateStatus")
    public String updateStatus(@RequestParam Long id, @RequestParam String status, HttpSession session, RedirectAttributes ra) {
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_MAKE_BLENDING")) {
            ra.addFlashAttribute("error", "You don't have permission to update blending status.");
            return "redirect:/blending";
        }
        Blending blend = blendingRepo.findById(id).orElse(null);
        if (blend == null) {
            ra.addFlashAttribute("error", "Blending record not found.");
            return "redirect:/blending";
        }
        if ("APPROVED".equalsIgnoreCase(status) && !"APPROVED".equalsIgnoreCase(blend.getStatus())) {
            boolean isRemnant = blend.getBlendingNumber() != null && !blend.getBlendingNumber().isBlank();
            Optional<Double> availOpt = computeAvailableStockForSource(blend.getBatchNumber(), blend.getGrade(), isRemnant, blend.getId());
            double qty = blend.getQuantity() != null ? blend.getQuantity() : 0.0;
            if (availOpt.isEmpty() || qty > availOpt.get()) {
                double avail = availOpt.map(v -> round(Math.max(0.0, v))).orElse(0.0);
                ra.addFlashAttribute("error", "Insufficient stock to approve! '" + blend.getBatchNumber()
                        + "' only has " + avail + "kg of " + blend.getGrade() + " remaining.");
                return "redirect:/blending";
            }
        }
        if ("REJECTED".equalsIgnoreCase(status) && !"REJECTED".equalsIgnoreCase(blend.getStatus())) {
            if (blend.isStockDeducted() && blend.getQuantity() != null && blend.getQuantity() > 0) {
                adjustStockProductionGrade(blend.getBatchNumber(), blend.getGrade(), blend.getQuantity());
                blend.setStockDeducted(false);
            }
        }
        blend.setStatus(status);
        blendingRepo.save(blend);
        return "redirect:/blending";
    }

    // AFTER
    @GetMapping("/blending/edit/{id}")
    public String editBlend(@PathVariable Long id, HttpSession session, Model model) {
        if (session.getAttribute("username") == null) return "redirect:/login";
        Blending blendToEdit = blendingRepo.findById(id).orElseThrow();

        // FIX (Issue A / Bug 1): the template's card list (and the JS invoiceData
        // extraction it feeds) is built from groupedBlends, not "blends". Without
        // this, the edit page renders zero .blend-card elements, so invoiceData
        // is empty and the Invoice Number dropdown has no options to auto-select.
        List<Blending> allBlends = blendingRepo.findAll();
        Map<String, List<Blending>> groupedBlends = allBlends.stream()
                .collect(Collectors.groupingBy(Blending::getInvoiceNumber));

        model.addAttribute("groupedBlends", groupedBlends);
        model.addAttribute("newBlend", blendToEdit);
        model.addAttribute("buyers", buyerRepo.findAll());
        return "blending";
    }
    @PostMapping("/blending/buyers/add")
    public String addBuyer(@RequestParam(required = false) String name, HttpSession session, RedirectAttributes ra) {
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_MAKE_BLENDING")) {
            ra.addFlashAttribute("error", "You don't have permission to manage buyers.");
            return "redirect:/blending";
        }
        String trimmedName = name != null ? name.trim() : "";
        if (trimmedName.isEmpty()) {
            ra.addFlashAttribute("error", "Buyer name cannot be empty.");
            return "redirect:/blending";
        }
        if (trimmedName.length() > 255) {
            ra.addFlashAttribute("error", "Buyer name cannot exceed 255 characters.");
            return "redirect:/blending";
        }
        if (buyerRepo.existsByNameIgnoreCase(trimmedName)) {
            ra.addFlashAttribute("error", "Buyer '" + trimmedName + "' already exists.");
            return "redirect:/blending";
        }
        try {
            Buyer buyer = new Buyer();
            buyer.setName(trimmedName);
            buyerRepo.save(buyer);
            ra.addFlashAttribute("success", "Buyer '" + trimmedName + "' added successfully.");
        } catch (DataIntegrityViolationException e) {
            ra.addFlashAttribute("error", "Buyer '" + trimmedName + "' already exists or could not be saved.");
        }
        return "redirect:/blending";
    }

    @PostMapping("/blending/buyers/update")
    public String updateBuyer(@RequestParam Long id, @RequestParam(required = false) String name, HttpSession session, RedirectAttributes ra) {
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_MAKE_BLENDING")) {
            ra.addFlashAttribute("error", "You don't have permission to manage buyers.");
            return "redirect:/blending";
        }
        Optional<Buyer> buyerOpt = buyerRepo.findById(id);
        if (buyerOpt.isEmpty()) {
            ra.addFlashAttribute("error", "Buyer not found.");
            return "redirect:/blending";
        }
        String trimmedName = name != null ? name.trim() : "";
        if (trimmedName.isEmpty()) {
            ra.addFlashAttribute("error", "Buyer name cannot be empty.");
            return "redirect:/blending";
        }
        if (trimmedName.length() > 255) {
            ra.addFlashAttribute("error", "Buyer name cannot exceed 255 characters.");
            return "redirect:/blending";
        }
        boolean duplicate = buyerRepo.findAll().stream()
                .anyMatch(b -> !b.getId().equals(id) && b.getName() != null && b.getName().equalsIgnoreCase(trimmedName));
        if (duplicate) {
            ra.addFlashAttribute("error", "Buyer '" + trimmedName + "' already exists.");
            return "redirect:/blending";
        }
        try {
            Buyer buyer = buyerOpt.get();
            buyer.setName(trimmedName);
            buyerRepo.save(buyer);
            ra.addFlashAttribute("success", "Buyer updated to '" + trimmedName + "'.");
        } catch (DataIntegrityViolationException e) {
            ra.addFlashAttribute("error", "Could not update buyer '" + trimmedName + "'.");
        }
        return "redirect:/blending";
    }

    @PostMapping("/blending/buyers/delete")
    public String deleteBuyer(@RequestParam Long id, HttpSession session, RedirectAttributes ra) {
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_MAKE_BLENDING")) {
            ra.addFlashAttribute("error", "You don't have permission to manage buyers.");
            return "redirect:/blending";
        }
        Optional<Buyer> buyerOpt = buyerRepo.findById(id);
        if (buyerOpt.isEmpty()) {
            ra.addFlashAttribute("error", "Buyer not found.");
            return "redirect:/blending";
        }
        String deletedName = buyerOpt.get().getName();
        buyerRepo.deleteById(id);
        ra.addFlashAttribute("success", "Buyer '" + deletedName + "' deleted.");
        return "redirect:/blending";
    }
    @GetMapping("/blending/dispatch-note/{id}")
    public String showDispatchNote(@PathVariable Long id, HttpSession session, RedirectAttributes ra, Model model) {
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_GENERATE_QR")) {
            ra.addFlashAttribute("error", "You don't have permission to generate QR codes / dispatch notes.");
            return "redirect:/blending";
        }
        Blending blend = blendingRepo.findById(id).orElseThrow();

        // Distribute package split according to the invoice's target total weight (proportional to this grade's share),
        // falling back to the actual blended quantity if no target weight is set.
        double actualGradeQty = blend.getQuantity() != null ? blend.getQuantity() : 0.0;
        List<Blending> invoiceLines = (blend.getInvoiceNumber() != null && !blend.getInvoiceNumber().isBlank())
                ? blendingRepo.findByInvoiceNumber(blend.getInvoiceNumber())
                : List.of(blend);
        Double targetTotalWeight = blend.getTargetTotalWeight();
        if (targetTotalWeight == null || targetTotalWeight <= 0) {
            targetTotalWeight = invoiceLines.stream()
                    .map(Blending::getTargetTotalWeight)
                    .filter(w -> w != null && w > 0)
                    .findFirst()
                    .orElse(null);
        }
        double invoiceActualTotal = invoiceLines.stream()
                .mapToDouble(b -> b.getQuantity() != null ? b.getQuantity() : 0.0)
                .sum();
        double totalQty = (targetTotalWeight != null && targetTotalWeight > 0 && invoiceActualTotal > 0)
                ? Math.round((targetTotalWeight * (actualGradeQty / invoiceActualTotal)) * 100.0) / 100.0
                : actualGradeQty;

        List<Double> defaultPackages = new ArrayList<>();
        double remaining = totalQty;
        while (remaining > 10.0) {
            defaultPackages.add(10.0);
            remaining = Math.round((remaining - 10.0) * 100.0) / 100.0;
        }
        if (remaining > 0) {
            defaultPackages.add(remaining);
        }

        String encodedFg = UriUtils.encodePathSegment(
                blend.getFinishedGoodNumber() != null ? blend.getFinishedGoodNumber() : "", StandardCharsets.UTF_8);
        String traceUrl = baseUrl + "/trace/" + encodedFg;
        String qrCode = QRGenerator.generateQRBase64(traceUrl, 300, 300);

        model.addAttribute("blend", blend);
        model.addAttribute("dispatchQty", totalQty);
        model.addAttribute("defaultPackages", defaultPackages);
        model.addAttribute("tareWeight", 1.700);
        model.addAttribute("qrCode", qrCode);
        return "dispatch_note_label";
    }

    @GetMapping("/blending/label/{id}")
    public String showQrLabel(@PathVariable Long id, HttpSession session, RedirectAttributes ra, Model model) {
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_GENERATE_QR")) {
            ra.addFlashAttribute("error", "You don't have permission to generate QR codes / dispatch notes.");
            return "redirect:/blending";
        }
        Blending blend = blendingRepo.findById(id).orElseThrow();
        String ipAddress;
        try { ipAddress = InetAddress.getLocalHost().getHostAddress(); }
        catch (UnknownHostException e) { ipAddress = "localhost"; }

        String encodedFg = UriUtils.encodePathSegment(
                blend.getFinishedGoodNumber() != null ? blend.getFinishedGoodNumber() : "", StandardCharsets.UTF_8);
        String traceUrl = baseUrl + "/trace/" + encodedFg;
        String qrBase64 = QRGenerator.generateQRBase64(traceUrl, 300, 300);

        model.addAttribute("blend", blend);
        model.addAttribute("qrCode", qrBase64);
        return "blend_label";
    }
}