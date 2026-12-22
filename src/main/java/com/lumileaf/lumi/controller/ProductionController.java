package com.lumileaf.lumi.controller;

import com.lumileaf.lumi.model.*;
import com.lumileaf.lumi.repository.*;
import com.lumileaf.lumi.repository.StockProductionRepository; // ✅ FIX: Explicitly imported the repository
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.core.io.Resource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import java.io.ByteArrayOutputStream;

import java.time.LocalDate;
import java.util.*;
import java.nio.file.*;
import java.io.IOException;
import java.util.stream.Collectors;
import java.util.Objects;
import com.lumileaf.lumi.util.BatchIdUtils;
import com.lumileaf.lumi.service.ContributionService;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import java.net.InetAddress;
import java.net.UnknownHostException;
import com.lumileaf.lumi.util.BatchIdUtils;
import com.lumileaf.qrcode.QRGenerator;
import org.springframework.beans.factory.annotation.Value;
import com.lumileaf.lumi.model.Admin;
import com.lumileaf.lumi.repository.AdminRepository;
import com.lumileaf.lumi.service.PermissionService;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.UriUtils;
import java.nio.charset.StandardCharsets;


@Controller
public class ProductionController {

    @Autowired private ProductionBatchRepository productionRepo;
    @Autowired private RollingPointRepository rollingPointRepo;
    @Autowired private BlendingRepository blendingRepo;
    @Autowired private WitheringPointRepository witheringPointRepo;
    @Autowired private WaitingPointRepository waitingPointRepo;
    @Autowired private BlendBalanceRepository blendBalanceRepo;
    @Autowired private StockProductionRepository stockProductionRepo;
    @Autowired private ContributionService contributionService;
    @Value("${app.base-url}")
    private String baseUrl;

    @Autowired private TemplateEngine templateEngine;
    @Autowired private AdminRepository adminRepo;
    @Autowired private PermissionService permissionService;

    private double roundToTwoDecimals(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private double nz(Double v) { return v != null ? v : 0.0; }

    // Adjusts an existing StockProduction lot when one of its batches is rejected on /production.
    // Preserves any grade breakdowns edited independently on /stock-production by subtracting
    // only the rejected batch's own amounts rather than wiping grades to 0.
    private void adjustStockLotOnBatchRejection(StockProduction lot, ProductionBatch rejectedBatch) {
        if (lot == null || rejectedBatch == null) return;

        double rejectedActual = nz(rejectedBatch.getActualMadeTea());
        List<ProductionBatch> remainingLinked = productionRepo.findAllByStockProductionId(lot.getId()).stream()
                .filter(b -> b != null && !"REJECTED".equals(b.getStatus()))
                .collect(Collectors.toList());

        double newTotal;
        if (!remainingLinked.isEmpty()) {
            newTotal = roundToTwoDecimals(remainingLinked.stream()
                    .mapToDouble(b -> nz(b.getActualMadeTea()))
                    .sum());
        } else {
            newTotal = Math.max(0.0, roundToTwoDecimals(nz(lot.getTotal()) - rejectedActual));
        }

        lot.setOp1(Math.max(0.0, roundToTwoDecimals(nz(lot.getOp1()) - nz(rejectedBatch.getOp1()))));
        lot.setOp(Math.max(0.0, roundToTwoDecimals(nz(lot.getOp()) - nz(rejectedBatch.getOp()))));
        lot.setOpa(Math.max(0.0, roundToTwoDecimals(nz(lot.getOpa()) - nz(rejectedBatch.getOpa()))));
        lot.setBop1(Math.max(0.0, roundToTwoDecimals(nz(lot.getBop1()) - nz(rejectedBatch.getBop1()))));
        lot.setPekoe(Math.max(0.0, roundToTwoDecimals(nz(lot.getPekoe()) - nz(rejectedBatch.getPekoe()))));
        lot.setBop(Math.max(0.0, roundToTwoDecimals(nz(lot.getBop()) - nz(rejectedBatch.getBop()))));
        lot.setBopf(Math.max(0.0, roundToTwoDecimals(nz(lot.getBopf()) - nz(rejectedBatch.getBopf()))));
        lot.setEb(Math.max(0.0, roundToTwoDecimals(nz(lot.getEb()) - nz(rejectedBatch.getEb()))));
        lot.setFfsp(Math.max(0.0, roundToTwoDecimals(nz(lot.getFfsp()) - nz(rejectedBatch.getFfsp()))));
        lot.setFfexs(Math.max(0.0, roundToTwoDecimals(nz(lot.getFfexs()) - nz(rejectedBatch.getFfexs()))));
        lot.setBop1A(Math.max(0.0, roundToTwoDecimals(nz(lot.getBop1A()) - nz(rejectedBatch.getBop1A()))));
        lot.setDust(Math.max(0.0, roundToTwoDecimals(nz(lot.getDust()) - nz(rejectedBatch.getDust()))));
        lot.setBm(Math.max(0.0, roundToTwoDecimals(nz(lot.getBm()) - nz(rejectedBatch.getBm()))));
        lot.setBp(Math.max(0.0, roundToTwoDecimals(nz(lot.getBp()) - nz(rejectedBatch.getBp()))));
        lot.setRefusedTea(Math.max(0.0, roundToTwoDecimals(nz(lot.getRefusedTea()) - nz(rejectedBatch.getRefusedTea()))));
        lot.setTotal(newTotal);

        if (nz(lot.getNotTestedQty()) > 0) {
            lot.setNotTestedQty(Math.max(0.0, roundToTwoDecimals(nz(lot.getNotTestedQty()) - rejectedActual)));
        }
        if (nz(lot.getTestedQty()) > newTotal) {
            lot.setTestedQty(newTotal);
        }
        stockProductionRepo.save(lot);
    }

    // Legacy fallback for batches consolidated before stockProductionId existed.
    private void resyncStockProductionLot(String batchLotNumber, ProductionBatch rejectedBatch) {
        if (batchLotNumber == null) return;
        for (StockProduction lot : stockProductionRepo.findAll()) {
            if (lot.getLotNumber() == null) continue;
            String[] sourceLots = lot.getLotNumber().split("\\s*\\+\\s*");
            boolean matches = Arrays.stream(sourceLots).anyMatch(s -> s.trim().equals(batchLotNumber.trim()));
            if (matches) {
                adjustStockLotOnBatchRejection(lot, rejectedBatch);
            }
        }
    }

    @GetMapping("/api/stock/view-pdf/{id}")
    @ResponseBody
    public ResponseEntity<Resource> viewPdf(@PathVariable Long id, HttpSession session) {
        StockProduction lot = stockProductionRepo.findById(id).orElse(null);
        if (lot == null || lot.getPdfReportPath() == null || lot.getPdfReportPath().isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        boolean isLoggedIn = session.getAttribute("username") != null;
        boolean isPublicApprovedLot = "APPROVED".equalsIgnoreCase(lot.getStatus());
        if (!isLoggedIn && !isPublicApprovedLot) {
            return ResponseEntity.status(401).build();
        }

        Path path = Paths.get(lot.getPdfReportPath());
        if (!Files.exists(path)) {
            return ResponseEntity.notFound().build();
        }
        Resource resource = new FileSystemResource(path.toFile());

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + path.getFileName().toString() + "\"")
                .contentType(MediaType.APPLICATION_PDF)
                .body(resource);
    }


    @GetMapping("/production")
    public String showProductionPage(
            @RequestParam(value = "date", required = false) String dateParam,
            @RequestParam(value = "success", required = false) String success,
            @RequestParam(value = "syncSuccess", required = false) String syncSuccess,
            @RequestParam(value = "deleted", required = false) String deleted,
            @RequestParam(value = "rejected", required = false) String rejected,
            HttpSession session, Model model) {

        String username = (String) session.getAttribute("username");
        if (username == null) return "redirect:/login";
        Admin admin = adminRepo.findByUsername(username);
        if ("QA".equals(session.getAttribute("role"))
                && (admin == null || !permissionService.hasPermission(admin, "QA_ACCESS_PRODUCTION_TAB"))) {
            return "redirect:/qa_dashboard?error=no_production_access";
        }

        // ── FIX (ProductionController #3): Previously filtered out CONSOLIDATED batches,
        // which hid them from /production entirely the moment they were sent to Stock
        // Production. Per requirements, a batch must remain visible in Production even
        // after being consolidated — so ALL statuses are now shown, no filter applied.
        List<ProductionBatch> allBatches = productionRepo.findAll();
        List<ProductionBatch> batchesToUpdate = new ArrayList<>();

        for (ProductionBatch batch : allBatches) {
            if (batch.getLotNumber() != null) {
                boolean needsUpdate = false;

                // 1. Fetch Rolling Date dynamically (prefer productionId which matches RollingPoint.batchId)
                String rpLookupKey = (batch.getProductionId() != null && !batch.getProductionId().isBlank())
                        ? batch.getProductionId().trim()
                        : batch.getLotNumber();
                Optional<RollingPoint> rpOpt = rollingPointRepo.findFirstByBatchId(rpLookupKey);
                if (rpOpt.isPresent()) {
                    RollingPoint rp = rpOpt.get();
                    LocalDate resolvedRollingDate = rp.getRollingDate() != null
                            ? rp.getRollingDate()
                            : rp.getEntryDate();
                    if (resolvedRollingDate != null && !resolvedRollingDate.equals(batch.getRollingDate())) {
                        batch.setRollingDate(resolvedRollingDate);
                        needsUpdate = true;
                    }
                    if (nz(batch.getDryDhool1()) == 0 && nz(batch.getDryDhool2()) == 0
                            && nz(batch.getDryDhool3()) == 0 && nz(batch.getDryBigBulk()) == 0
                            && rp.isDryingCompleted()) {
                        batch.setDryDhool1(rp.getDryD1());
                        batch.setDryDhool2(rp.getDryD2());
                        batch.setDryDhool3(rp.getDryD3());
                        batch.setDryBigBulk(rp.getDryBigBulk());
                        needsUpdate = true;
                    }
                }

                // Sync Actual Made Tea from sum of drying dhools when Actual is missing/zero
                if (batch.getActualMadeTea() == null || batch.getActualMadeTea() <= 0) {
                    double drySum = roundToTwoDecimals(
                            nz(batch.getDryDhool1()) + nz(batch.getDryDhool2())
                            + nz(batch.getDryDhool3()) + nz(batch.getDryBigBulk()));
                    if (drySum > 0) {
                        batch.setActualMadeTea(drySum);
                        needsUpdate = true;
                    }
                }

                // ── FIX (ProductionController #4, replaces old FIX #14): The old code derived
                // a "normalizedBatchId" from batch.getLotNumber() (the PRODUCTION lot number,
                // e.g. "LOTFA2606-2") by regex-stripping section suffixes, then looked up
                // WaitingPoint by that value. But WaitingPoint.batchId lives in a completely
                // different ID space — the raw weighing/gate batch ID (e.g. "113 ( ESTATE )").
                // These never matched, which is why green leaf date/weight silently failed to
                // populate. Now we use batch.getProductionId() directly — the raw weighing
                // batch ID stored by RollingController.saveRollingRecord() — with no
                // transformation needed, since it's already in the correct ID space.
                // ── FIX (Issue 5): productionId may be a single gate batch ID, or a
                // "+"-joined combined ID (e.g. "113 ( ESTATE ) + 114 ( LOTFA )") when
                // multiple withering batches were processed together. WaitingPoint rows
                // are always stored as individual, un-joined batch IDs, so an exact-match
                // lookup on the full joined string never returns anything. Split on "+"
                // and query + aggregate every sub-batch, matching the pattern already
                // used in RollingController/ProductionController's trace lookups.
                List<WaitingPoint> gateRecords = new ArrayList<>();
                if (batch.getProductionId() != null && !batch.getProductionId().isBlank()) {
                    for (String trimmedSubId : BatchIdUtils.splitSubBatchIds(batch.getProductionId())) {
                        List<WaitingPoint> subRecords = waitingPointRepo.findByBatchId(trimmedSubId);
                        if (subRecords != null) {
                            gateRecords.addAll(subRecords);
                        }
                    }
                }

                if (gateRecords.isEmpty()) {
                    System.out.println("⚠️  WARNING: No waiting point records found for weighing batch: "
                            + batch.getProductionId() + " (production lot: " + batch.getLotNumber() + ")");
                }

                // ✅ FIX #7 & #14: ALWAYS populate dates and weights from CSV, regardless of status
                // This ensures green leaf data is available immediately on every page load
                if (!gateRecords.isEmpty()) {
                    Optional<LocalDate> earliestWeighingDate = gateRecords.stream()
                            .map(WaitingPoint::getDate)
                            .filter(Objects::nonNull)
                            .min(LocalDate::compareTo);

                    if (earliestWeighingDate.isPresent()) {
                        LocalDate csvDate = earliestWeighingDate.get();
                        batch.setTransactionDate(csvDate);
                        // ✅ ONLY set productionDate if null (never overwrite existing)
                        if (batch.getProductionDate() == null) {
                            batch.setProductionDate(csvDate);
                        }
                        needsUpdate = true;
                        System.out.println("✅ Green Leaf Date set to: " + csvDate + " for batch: " + batch.getLotNumber());
                    }

                    // ✅ FIX #14: Sum ALL weights from waiting point (green leaf amount)
                    double totalGateWeight = gateRecords.stream()
                            .filter(w -> w.getWeight() != null)
                            .mapToDouble(WaitingPoint::getWeight)
                            .sum();

                    totalGateWeight = roundToTwoDecimals(totalGateWeight);

                    if (totalGateWeight > 0 && (batch.getGreenLeavesQty() == null || batch.getGreenLeavesQty() <= 0)) {
                        batch.setGreenLeavesQty(totalGateWeight);
                        batch.setEstimatedMadeTea(roundToTwoDecimals(totalGateWeight * 0.215));
                        needsUpdate = true;
                        System.out.println("✅ Green Leaves set to: " + totalGateWeight + " kg for batch: " + batch.getLotNumber());
                    }
                }

                if (needsUpdate) {
                    batchesToUpdate.add(batch);
                }
            }
        }

        // Perform batch save
        if (!batchesToUpdate.isEmpty()) {
            productionRepo.saveAll(batchesToUpdate);
        }

        // Sort newest first by rollingDate (fallback transactionDate / productionDate), then id desc
        allBatches.sort(Comparator
                .comparing((ProductionBatch b) -> b.getRollingDate() != null ? b.getRollingDate()
                        : (b.getTransactionDate() != null ? b.getTransactionDate() : b.getProductionDate()),
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(b -> b.getId() != null ? b.getId() : 0L)
                .reversed());

        model.addAttribute("batches", allBatches);
        model.addAttribute("newBatch", new ProductionBatch());
        return "production";
    }

    private final String UPLOAD_DIR = "./uploads/";

    @PostMapping("/api/stock/upload-pdf/{id}")
    @ResponseBody
    public ResponseEntity<?> uploadPdf(@PathVariable Long id, @RequestParam("file") MultipartFile file, HttpSession session) {
        if (session.getAttribute("username") == null) {
            return ResponseEntity.status(401).body(Map.of("success", false, "message", "Unauthorized"));
        }
        try {
            StockProduction lot = stockProductionRepo.findById(id).orElse(null);
            if (lot == null) {
                return ResponseEntity.status(404).body(Map.of("success", false, "message", "Lot not found"));
            }
            if (file.isEmpty()) {
                return ResponseEntity.badRequest().body(Map.of("success", false, "message", "Uploaded file is empty"));
            }
            String rawName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "report.pdf";
            String safeName = Paths.get(rawName).getFileName().toString().replaceAll("[^a-zA-Z0-9._-]", "_");
            String contentType = file.getContentType();
            if (!safeName.toLowerCase().endsWith(".pdf")
                    && (contentType == null || !contentType.equalsIgnoreCase("application/pdf"))) {
                return ResponseEntity.badRequest().body(Map.of("success", false, "message", "Only PDF files are allowed"));
            }
            if (safeName.length() > 120) {
                String ext = safeName.toLowerCase().endsWith(".pdf") ? ".pdf" : "";
                safeName = safeName.substring(0, 120 - ext.length()) + ext;
            }

            Path uploadPath = Paths.get(UPLOAD_DIR).toAbsolutePath().normalize();
            if (!Files.exists(uploadPath)) Files.createDirectories(uploadPath);

            String fileName = System.currentTimeMillis() + "_" + safeName;
            Path filePath = uploadPath.resolve(fileName).normalize();
            if (!filePath.startsWith(uploadPath)) {
                return ResponseEntity.badRequest().body(Map.of("success", false, "message", "Invalid filename"));
            }
            Files.copy(file.getInputStream(), filePath, StandardCopyOption.REPLACE_EXISTING);

            lot.setPdfReportPath(filePath.toString());
            lot.setStatus("TESTED");
            if (lot.getTestedQty() == null || lot.getTestedQty() == 0.0) {
                lot.setTestedQty(lot.getTotal() != null ? lot.getTotal() : 0.0);
            }
            stockProductionRepo.save(lot);

            // ✅ FIX #1: Return JSON response for SweetAlert trigger
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "message", "Lab Report uploaded successfully",
                    "lotId", lot.getId(),
                    "status", lot.getStatus()
            ));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of(
                    "success", false,
                    "message", "Error saving file: " + e.getMessage()
            ));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of(
                    "success", false,
                    "message", "Upload failed: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())
            ));
        }
    }

    @PostMapping("/production/save")
    public String saveBatch(@ModelAttribute("newBatch") ProductionBatch batch, HttpSession session) {
        String role = (String) session.getAttribute("role");
        String username = (String) session.getAttribute("username");
        if (username == null) return "redirect:/login";

        ProductionBatch batchToSave;
        if (batch.getId() != null) {
            batchToSave = productionRepo.findById(batch.getId()).orElse(new ProductionBatch());
        } else {
            List<ProductionBatch> existingMatches = productionRepo.findAllByLotNumberAndRollingDate(
                    batch.getLotNumber(), batch.getProductionDate());
            batchToSave = (existingMatches != null && !existingMatches.isEmpty())
                    ? existingMatches.get(0)
                    : new ProductionBatch();
        }

        batchToSave.setLotNumber(batch.getLotNumber());

        // ✅ FIX #3: ONLY update production date if batch is new
        // If batch already has a production date, NEVER overwrite it
        if (batchToSave.getProductionDate() == null && batch.getProductionDate() != null) {
            batchToSave.setProductionDate(batch.getProductionDate());
        }

        updateGradesInternal(batchToSave, batch);

        // ✅ FIX SET 1: Actual Made Tea is now a manually entered ceiling — no longer
        // derived from the sum of grades. Only overwrite it when the form actually
        // submitted a value.
        if (batch.getActualMadeTea() != null) {
            batchToSave.setActualMadeTea(roundToTwoDecimals(batch.getActualMadeTea()));
        }

        if ("QA".equals(role)) {
            // FIX (Issue 4): production.html's form has no humidity input field, so
            // `batch.getHumidity()` is always 0.0 (the entity's default) on every
            // submit from this page — never a real value. Only overwrite the stored
            // humidity when a genuine positive reading was actually submitted;
            // otherwise leave whatever QA Drying already recorded untouched.
            if (batch.getHumidity() != null && batch.getHumidity() > 0) {
                batchToSave.setHumidity(batch.getHumidity());
            }
            batchToSave.setStatus(batch.getStatus());
        } else {
            batchToSave.setDryingOfficer(username);
            batchToSave.setTemperature(batch.getTemperature());
            batchToSave.setMoistureContent(batch.getMoistureContent());
            if (batch.getGreenLeavesQty() != null) {
                double roundedGreenLeaves = roundToTwoDecimals(batch.getGreenLeavesQty());
                batchToSave.setGreenLeavesQty(roundedGreenLeaves);
                batchToSave.setEstimatedMadeTea(roundToTwoDecimals(roundedGreenLeaves * 0.215));
            }
            if (batchToSave.getStatus() == null || batchToSave.getStatus().isEmpty()) {
                batchToSave.setStatus("PENDING");
            }
        }
        // ✅ NEW: If status is changing to DRYING, set the drying date
        if ("DRYING".equalsIgnoreCase(batch.getStatus()) && batchToSave.getDryingDate() == null) {
            batchToSave.setDryingDate(LocalDate.now());
        }

        productionRepo.save(batchToSave);
        // FIX (Issue 3 / Option A): once a batch is CONSOLIDATED into Stock Production,
        // Stock Production's grade breakdown becomes independently owned (editable only
        // via "Edit Production" on the Stock Production tab). Production-tab edits after
        // consolidation must no longer resync/overwrite it — that resync call is removed
        // here and in updateBatchCellInlineCell(). It's intentionally kept in
        // rejectBatch() below, since deducting a rejected batch's tea from an already-
        // consolidated stock lot is a separate, existing, intentional feature.
        return "redirect:/production?success";
    }

    @PostMapping("/qa/approve-drying")
    public String approveDryingRecord(@RequestParam("id") Long id,
                                      @RequestParam("humidity") Double humidity,
                                      @RequestParam("status") String status,
                                      HttpSession session) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        ProductionBatch batch = productionRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Invalid batch ID: " + id));

        batch.setHumidity(humidity);
        batch.setStatus(status);
        productionRepo.save(batch);

        return "redirect:/production?syncSuccess";
    }

    @PostMapping("/api/production/update-cell")
    @ResponseBody
    public ResponseEntity<?> updateBatchCellInlineCell(@RequestParam("id") Long id,
                                                       @RequestParam("field") String field,
                                                       @RequestParam("value") Double value,
                                                       HttpSession session) {
        if (session.getAttribute("username") == null) {
            return ResponseEntity.status(401).body(Map.of("success", false, "message", "Unauthorized"));
        }
        if (value == null || value < 0) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "Value cannot be negative"));
        }
        double cleanVal = roundToTwoDecimals(value);
        try {
            ProductionBatch batch = productionRepo.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("Target Batch row not found"));

            switch (field.toUpperCase()) {
                case "OP1":   batch.setOp1(cleanVal); break;
                case "OPA":   batch.setOpa(cleanVal); break;
                case "BOP1":  batch.setBop1(cleanVal); break;
                case "PEKOE": batch.setPekoe(cleanVal); break;
                case "BOP":   batch.setBop(cleanVal); break;
                case "BOPF":  batch.setBopf(cleanVal); break;
                case "EB":    batch.setEb(cleanVal); break;
                case "FFSP":  batch.setFfsp(cleanVal); break;
                case "FFEXS": batch.setFfexs(cleanVal); break;
                case "BOP1A": batch.setBop1A(cleanVal); break;
                case "DUST":  batch.setDust(cleanVal); break;
                case "BM":    batch.setBm(cleanVal); break;
                case "BP":    batch.setBp(cleanVal); break;
                case "REFUSE": batch.setRefusedTea(cleanVal); break;
                default: return ResponseEntity.badRequest().body("Unknown grade column mapping");
            }

            // ✅ FIX SET 1: Actual Made Tea is a manual ceiling — inline grade edits no
            // longer recalculate it. Instead validate the new grade sum doesn't exceed it.
            double gradeSum = calculateTotal(batch);
            double ceiling = batch.getActualMadeTea() != null ? batch.getActualMadeTea() : 0.0;

            if (ceiling > 0 && roundToTwoDecimals(gradeSum) > roundToTwoDecimals(ceiling)) {
                return ResponseEntity.badRequest().body(Map.of(
                        "success", false,
                        "message", "Sum of grades (" + roundToTwoDecimals(gradeSum) + " kg) cannot exceed Actual Made (" + roundToTwoDecimals(ceiling) + " kg)."
                ));
            }

            productionRepo.save(batch);
            // FIX (Issue 3 / Option A): see saveBatch() above — inline grade edits on the
            // Production tab must no longer overwrite an already-consolidated Stock
            // Production lot's grade breakdown.

            return ResponseEntity.ok(Map.of("success", true, "updatedTotal", ceiling));
        } catch(Exception e) {
            return ResponseEntity.internalServerError().body("Error: " + e.getMessage());
        }
    }

    @PostMapping("/api/production/consolidate")
    @ResponseBody
    @Transactional
    public ResponseEntity<?> consolidate(@RequestBody List<Long> ids, HttpSession session) {
        if (session.getAttribute("username") == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        try {
            List<ProductionBatch> batches = productionRepo.findAllById(ids);
            if (batches.isEmpty()) return ResponseEntity.badRequest().body("No batches found");

            List<String> invalidStatusLots = batches.stream()
                    .filter(b -> "CONSOLIDATED".equals(b.getStatus()) || "REJECTED".equals(b.getStatus()))
                    .map(ProductionBatch::getLotNumber)
                    .collect(Collectors.toList());
            if (!invalidStatusLots.isEmpty()) {
                return ResponseEntity.badRequest().body(
                        "Cannot send to Stock Production — batch(es) already consolidated or rejected: "
                                + String.join(", ", invalidStatusLots));
            }

            // ✅ FIX SET 2: Block consolidation if any selected batch is missing its
            // Actual Made Tea amount — Stock Production totals are keyed off it.
            List<String> missingActual = batches.stream()
                    .filter(b -> b.getActualMadeTea() == null || b.getActualMadeTea() <= 0)
                    .map(ProductionBatch::getLotNumber)
                    .collect(Collectors.toList());

            if (!missingActual.isEmpty()) {
                return ResponseEntity.badRequest().body(
                        "Cannot send to Stock Production — missing Actual Made Tea amount for batch(es): "
                                + String.join(", ", missingActual));
            }

            LinkedHashSet<String> distinctLotNumbers = new LinkedHashSet<>();
            for (ProductionBatch b : batches) {
                if (b.getLotNumber() != null && !b.getLotNumber().isBlank()) {
                    distinctLotNumbers.add(b.getLotNumber().trim());
                }
            }
            if (distinctLotNumbers.isEmpty()) {
                return ResponseEntity.badRequest().body("Selected batches are missing a lot number.");
            }
            String targetLotNumber = String.join(" + ", distinctLotNumbers);

            Optional<StockProduction> existingOpt = stockProductionRepo.findByLotNumber(targetLotNumber);
            StockProduction lot;
            boolean mergingIntoExisting = existingOpt.isPresent();
            if (mergingIntoExisting) {
                lot = existingOpt.get();
                if ("REJECTED".equals(lot.getStatus())) {
                    return ResponseEntity.badRequest().body(
                            "Cannot add batches to lot " + targetLotNumber + " because it is REJECTED in Stock Production.");
                }
            } else {
                lot = new StockProduction();
                lot.setCreatedDate(LocalDate.now());
                lot.setLotNumber(targetLotNumber);
                lot.setOp1(0.0); lot.setOp(0.0); lot.setOpa(0.0); lot.setBop1(0.0); lot.setPekoe(0.0);
                lot.setBop(0.0); lot.setBopf(0.0); lot.setEb(0.0); lot.setFfsp(0.0);
                lot.setFfexs(0.0); lot.setBop1A(0.0); lot.setDust(0.0); lot.setBm(0.0); lot.setBp(0.0);
                lot.setRefusedTea(0.0);
                lot.setTotal(0.0);
            }

            double addedActual = 0;
            double addOp1 = 0, addOp = 0, addOpa = 0, addBop1 = 0, addPekoe = 0, addBop = 0, addBopf = 0;
            double addEb = 0, addFfsp = 0, addFfexs = 0, addBop1a = 0, addDust = 0, addBm = 0, addBp = 0, addRefuse = 0;

            for (ProductionBatch b : batches) {
                addOp1 += nz(b.getOp1());
                addOp += nz(b.getOp());
                addOpa += nz(b.getOpa());
                addBop1 += nz(b.getBop1());
                addPekoe += nz(b.getPekoe());
                addBop += nz(b.getBop());
                addBopf += nz(b.getBopf());
                addEb += nz(b.getEb());
                addFfsp += nz(b.getFfsp());
                addFfexs += nz(b.getFfexs());
                addBop1a += nz(b.getBop1A());
                addDust += nz(b.getDust());
                addBm += nz(b.getBm());
                addBp += nz(b.getBp());
                addRefuse += nz(b.getRefusedTea());
                addedActual += nz(b.getActualMadeTea());
            }

            lot.setOp1(roundToTwoDecimals(nz(lot.getOp1()) + addOp1));
            lot.setOp(roundToTwoDecimals(nz(lot.getOp()) + addOp));
            lot.setOpa(roundToTwoDecimals(nz(lot.getOpa()) + addOpa));
            lot.setBop1(roundToTwoDecimals(nz(lot.getBop1()) + addBop1));
            lot.setPekoe(roundToTwoDecimals(nz(lot.getPekoe()) + addPekoe));
            lot.setBop(roundToTwoDecimals(nz(lot.getBop()) + addBop));
            lot.setBopf(roundToTwoDecimals(nz(lot.getBopf()) + addBopf));
            lot.setEb(roundToTwoDecimals(nz(lot.getEb()) + addEb));
            lot.setFfsp(roundToTwoDecimals(nz(lot.getFfsp()) + addFfsp));
            lot.setFfexs(roundToTwoDecimals(nz(lot.getFfexs()) + addFfexs));
            lot.setBop1A(roundToTwoDecimals(nz(lot.getBop1A()) + addBop1a));
            lot.setDust(roundToTwoDecimals(nz(lot.getDust()) + addDust));
            lot.setBm(roundToTwoDecimals(nz(lot.getBm()) + addBm));
            lot.setBp(roundToTwoDecimals(nz(lot.getBp()) + addBp));
            lot.setRefusedTea(roundToTwoDecimals(nz(lot.getRefusedTea()) + addRefuse));
            lot.setTotal(roundToTwoDecimals(nz(lot.getTotal()) + addedActual));

            if (mergingIntoExisting) {
                if (nz(lot.getTestedQty()) > 0 || nz(lot.getNotTestedQty()) > 0) {
                    lot.setNotTestedQty(roundToTwoDecimals(nz(lot.getNotTestedQty()) + addedActual));
                }
                if ("APPROVED".equals(lot.getStatus())) {
                    lot.setStatus(lot.getPdfReportPath() != null && !lot.getPdfReportPath().isBlank()
                            ? "TESTED" : "NOT TESTED");
                }
            }

            lot = stockProductionRepo.save(lot);

            for (ProductionBatch b : batches) {
                b.setStatus("CONSOLIDATED");
                b.setStockProductionId(lot.getId());
            }
            productionRepo.saveAll(batches);

            return ResponseEntity.ok("Success");
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body("Error: " + e.getMessage());
        }
    }

    private double calculateTotal(ProductionBatch b) {
        return (b.getOp1()!=null?b.getOp1():0) + (b.getOpa()!=null?b.getOpa():0) +
                (b.getBop1()!=null?b.getBop1():0) + (b.getPekoe()!=null?b.getPekoe():0) +
                (b.getBop()!=null?b.getBop():0) + (b.getBopf()!=null?b.getBopf():0) +
                (b.getEb()!=null?b.getEb():0) + (b.getFfsp()!=null?b.getFfsp():0) +
                (b.getFfexs()!=null?b.getFfexs():0) + (b.getBop1A()!=null?b.getBop1A():0) + (b.getDust()!=null?b.getDust():0) +
                (b.getBm()!=null?b.getBm():0) + (b.getBp()!=null?b.getBp():0) +
                (b.getRefusedTea()!=null?b.getRefusedTea():0);
    }

    private void updateGradesInternal(ProductionBatch target, ProductionBatch source) {
        if (source.getOp1() != null) target.setOp1(source.getOp1());
        if (source.getOpa() != null) target.setOpa(source.getOpa());
        if (source.getBop1() != null) target.setBop1(source.getBop1());
        if (source.getPekoe() != null) target.setPekoe(source.getPekoe());
        if (source.getBop() != null) target.setBop(source.getBop());
        if (source.getBopf() != null) target.setBopf(source.getBopf());
        if (source.getEb() != null) target.setEb(source.getEb());
        if (source.getFfsp() != null) target.setFfsp(source.getFfsp());
        if (source.getFfexs() != null) target.setFfexs(source.getFfexs());
        if (source.getBop1A() != null) target.setBop1A(source.getBop1A());
        if (source.getDust() != null) target.setDust(source.getDust());
        if (source.getBm() != null) target.setBm(source.getBm());
        if (source.getBp() != null) target.setBp(source.getBp());
        if (source.getRefusedTea() != null) target.setRefusedTea(source.getRefusedTea());
    }

    @GetMapping("/production/delete/{id}")
    public String deleteBatch(@PathVariable Long id, HttpSession session) {
        if (session.getAttribute("username") == null) return "redirect:/login";
        productionRepo.deleteById(id);
        return "redirect:/production?deleted";
    }

    @PostMapping("/production/reject")
    public String rejectBatch(@RequestParam Long id, @RequestParam String note, HttpSession session) {
        if (session.getAttribute("username") == null) return "redirect:/login";
        ProductionBatch batch = productionRepo.findById(id).orElseThrow();
        boolean wasConsolidated = "CONSOLIDATED".equals(batch.getStatus()) || batch.getStockProductionId() != null;
        Long linkedStockId = batch.getStockProductionId();

        batch.setStatus("REJECTED");
        batch.setRejectNote(note);
        batch.setStockProductionId(null);
        productionRepo.save(batch);

        if (wasConsolidated) {
            if (linkedStockId != null) {
                stockProductionRepo.findById(linkedStockId)
                        .ifPresent(lot -> adjustStockLotOnBatchRejection(lot, batch));
            } else {
                resyncStockProductionLot(batch.getLotNumber(), batch);
            }
        }
        return "redirect:/production?rejected";
    }

    @GetMapping("/stock-production")
    public String showStockProductionPage(HttpSession session, Model model) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";

        List<StockProduction> allLots = stockProductionRepo.findAll();
        Collections.reverse(allLots);

        List<ProductionBatch> allBatches = productionRepo.findAll();
        Map<Long, List<ProductionBatch>> lotBatchesMap = new HashMap<>();
        Map<Long, Boolean> greenTeaMap = new HashMap<>();
        for (StockProduction lot : allLots) {
            List<ProductionBatch> linked = productionRepo.findAllByStockProductionId(lot.getId()).stream()
                    .filter(b -> !"REJECTED".equals(b.getStatus()))
                    .collect(Collectors.toList());
            if (linked.isEmpty() && lot.getLotNumber() != null) {
                Set<String> lotTokens = Arrays.stream(lot.getLotNumber().split("\\s*\\+\\s*"))
                        .map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
                linked = allBatches.stream()
                        .filter(b -> b.getStockProductionId() == null && "CONSOLIDATED".equals(b.getStatus())
                                && b.getLotNumber() != null && lotTokens.contains(b.getLotNumber().trim()))
                        .collect(Collectors.toList());
            }
            lotBatchesMap.put(lot.getId(), linked);
            boolean isGt = BatchIdUtils.isGreenTea(lot.getLotNumber())
                    || linked.stream().anyMatch(b -> BatchIdUtils.isGreenTea(b.getLotNumber()) || BatchIdUtils.isGreenTea(b.getProductionId()));
            greenTeaMap.put(lot.getId(), isGt);
        }

        model.addAttribute("consolidatedLots", allLots);
        model.addAttribute("lotBatchesMap", lotBatchesMap);
        model.addAttribute("greenTeaMap", greenTeaMap);
        return "stock_production";
    }

    @GetMapping("/stock-production/report/view/{id}")
    @ResponseBody
    public ResponseEntity<byte[]> streamPdfReport(@PathVariable("id") Long id, HttpSession session) {
        if (session.getAttribute("username") == null) {
            return ResponseEntity.status(401).build();
        }
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {

            StockProduction lot = stockProductionRepo.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("Invalid lot ID: " + id));

            Context context = new Context();
            context.setVariable("lot", lot);
            context.setVariable("isGreenTea", BatchIdUtils.isGreenTea(lot.getLotNumber()));
            context.setVariable("title", "ORGANICS STOCK BALANCE REPORT");

            String htmlContent = templateEngine.process("pdf_stock_report", context);

            PdfRendererBuilder builder = new PdfRendererBuilder();
            builder.useFastMode();
            builder.withHtmlContent(htmlContent, "/");
            builder.toStream(baos);
            builder.run();

            byte[] pdfBytes = baos.toByteArray();
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_PDF);
            headers.add("Content-Disposition", "inline; filename=Stock_Report_" + lot.getLotNumber() + ".pdf");

            return ResponseEntity.ok().headers(headers).body(pdfBytes);

        } catch (Exception e) {
            e.printStackTrace();
            return ResponseEntity.internalServerError().build();
        }
    }


    @GetMapping("/trace/invoice/{invoiceNumber}")
    public String traceMasterInvoice(@PathVariable String invoiceNumber,
                                     @RequestParam(value = "scan", required = false) String scan,
                                     Model model) {
        List<Blending> blendItems = blendingRepo.findByInvoiceNumber(invoiceNumber);

        if (blendItems.isEmpty()) {
            return "redirect:/blending?error=Invoice Not Found";
        }

        String encodedInvoice = UriUtils.encodePathSegment(invoiceNumber, StandardCharsets.UTF_8);
        String traceUrl = baseUrl + "/trace/invoice/" + encodedInvoice + "?scan=1";
        String qrCode = QRGenerator.generateQRBase64(traceUrl, 400, 400);
        model.addAttribute("qrCode", qrCode);
        model.addAttribute("showQr", scan == null);

        model.addAttribute("invoiceNumber", invoiceNumber);
        model.addAttribute("buyer", blendItems.get(0).getBuyerInfo());
        model.addAttribute("productName", blendItems.get(0).getProductName());

        List<Map<String, Object>> traceTree = new ArrayList<>();

        for (Blending item : blendItems) {
            Map<String, Object> node = new HashMap<>();
            node.put("grade", item.getGrade());
            node.put("quantity", item.getQuantity());
            node.put("batchNumber", item.getBatchNumber());
            node.put("blendingRef", item.getBlendingNumber());
            node.put("status", item.getStatus());
            node.put("stockLot", null);
            node.put("stockBatches", null);

            if (!"FROM-REMNANTS".equals(item.getBatchNumber())) {
                String batchId = item.getBatchNumber();

                // If this batchId refers to a StockProduction lot, expose the stock lot and its source batches
                Optional<StockProduction> stockOpt = stockProductionRepo.findByLotNumber(batchId);
                if (stockOpt.isPresent()) {
                    StockProduction stockLot = stockOpt.get();
                    node.put("stockLot", stockLot);

                    // Display lot normalized to a single code: the first sub-token (e.g. "112EST")
                    String displayLot = Arrays.stream(stockLot.getLotNumber().split("\\s*\\+\\s*"))
                            .map(String::trim)
                            .filter(s -> !s.isEmpty())
                            .findFirst()
                            .orElse(stockLot.getLotNumber());
                    node.put("displayLotNumber", displayLot);

                    // Build a lightweight list of constituent production batches with richer metadata
                    List<ProductionBatch> resolvedSourceBatches = resolveBatchesForStockLot(stockLot);
                    List<Map<String, Object>> stockBatchesInfo = new ArrayList<>();
                    for (ProductionBatch b : resolvedSourceBatches) {
                        // Keep both a normalized single-token label for display and the full lot string
                        String lotSingle = Arrays.stream(b.getLotNumber().split("\\s*\\+\\s*"))
                                .map(String::trim)
                                .filter(s -> !s.isEmpty())
                                .findFirst()
                                .orElse(b.getLotNumber());

                        Map<String, Object> sbInfo = new HashMap<>();
                        sbInfo.put("id", b.getId());                         // DB id (useful for fetching contributions)
                        sbInfo.put("lotNumber", lotSingle);                   // short display token (e.g. "112EST")
                        sbInfo.put("lotNumberFull", b.getLotNumber());       // full stored lot string (may contain "+")
                        if (b.getProductionId() != null && !b.getProductionId().isBlank()) {
                            sbInfo.put("productionId", b.getProductionId()); // gate/weighing batch id if available
                        }
                        String s = b.getStatus();
                        // Do not expose the literal "CONSOLIDATED" to the UI; only show meaningful statuses
                        if (s != null && !"CONSOLIDATED".equalsIgnoreCase(s)) {
                            sbInfo.put("status", s);
                        }
                        stockBatchesInfo.add(sbInfo);
                    }
                    node.put("stockBatches", stockBatchesInfo.isEmpty() ? null : stockBatchesInfo);

                    // Farmer contributions based on the resolved source batches (Actual Made Tea if present)
                    List<FarmerContribution> lotContributions = contributionService.getLotContributionsByActualMadeTea(resolvedSourceBatches);
                    double lineQty = item.getQuantity() != null ? item.getQuantity() : 0.0;
                    List<Map<String, Object>> scaledContributions = new ArrayList<>();
                    for (FarmerContribution fc : lotContributions) {
                        double allocatedKg = Math.round((fc.getPercent() / 100.0) * lineQty * 100.0) / 100.0;
                        scaledContributions.add(Map.of(
                                "supplierId", fc.getSupplierId(),
                                "supplierName", fc.getSupplierName(),
                                "percent", fc.getPercent(),
                                "allocatedKg", allocatedKg
                        ));
                    }
                    node.put("farmerContributions", scaledContributions);

                    // Aggregate rolling/withering/waiting across all resolved production batches
                    List<WitheringPoint> witheringRecords = new ArrayList<>();
                    List<WaitingPoint> waitingRecords = new ArrayList<>();

                    // Representative rolling (first source batch with a productionId)
                    ProductionBatch representative = resolvedSourceBatches.stream()
                            .filter(b -> b != null && b.getProductionId() != null && !b.getProductionId().isBlank())
                            .findFirst()
                            .orElse(null);

                    node.put("production", representative); // keep template behavior: representative if present

                    if (representative != null && representative.getProductionId() != null && !representative.getProductionId().isBlank()) {
                        List<String> repSubIds = BatchIdUtils.splitSubBatchIds(representative.getProductionId());
                        if (!repSubIds.isEmpty()) {
                            node.put("rolling", rollingPointRepo.findFirstByBatchId(repSubIds.get(0)).orElse(null));
                        } else {
                            node.put("rolling", null);
                        }
                    } else {
                        node.put("rolling", null);
                    }

                    for (ProductionBatch pb : resolvedSourceBatches) {
                        if (pb == null) continue;
                        String gateId = pb.getProductionId();
                        if (gateId == null || gateId.isBlank()) continue;
                        for (String subId : BatchIdUtils.splitSubBatchIds(gateId)) {
                            witheringPointRepo.findFirstByBatchId(subId).ifPresent(witheringRecords::add);
                            waitingPointRepo.findFirstByBatchId(subId).ifPresent(waitingRecords::add);
                        }
                    }

                    node.put("withering", witheringRecords.isEmpty() ? null : witheringRecords);
                    node.put("waiting", waitingRecords.isEmpty() ? null : waitingRecords);

                } else {
                    // Normal ProductionBatch lot handling (existing behavior), but add displayLotNumber too
                    List<ProductionBatch> productionList = productionRepo.findAllByLotNumber(batchId);

                    ProductionBatch representative = productionList.stream()
                            .filter(Objects::nonNull)
                            .max(Comparator.comparing(p -> p.getId() != null ? p.getId() : 0L))
                            .orElse(null);

                    node.put("production", representative);

                    // Provide a normalized display lot number (first token) for UI
                    String displayLot = representative != null && representative.getLotNumber() != null
                            ? Arrays.stream(representative.getLotNumber().split("\\s*\\+\\s*"))
                            .map(String::trim)
                            .filter(s -> !s.isEmpty())
                            .findFirst()
                            .orElse(representative != null ? representative.getLotNumber() : batchId)
                            : batchId;
                    node.put("displayLotNumber", displayLot);

                    // Farmer contributions based on all resolved batches (Actual Made Tea if present)
                    List<FarmerContribution> lotContributions = contributionService.getLotContributionsByActualMadeTea(productionList);
                    double lineQty = item.getQuantity() != null ? item.getQuantity() : 0.0;
                    List<Map<String, Object>> scaledContributions = new ArrayList<>();
                    for (FarmerContribution fc : lotContributions) {
                        double allocatedKg = Math.round((fc.getPercent() / 100.0) * lineQty * 100.0) / 100.0;
                        scaledContributions.add(Map.of(
                                "supplierId", fc.getSupplierId(),
                                "supplierName", fc.getSupplierName(),
                                "percent", fc.getPercent(),
                                "allocatedKg", allocatedKg
                        ));
                    }
                    node.put("farmerContributions", scaledContributions);

                    // Aggregate rolling/withering/waiting across all resolved production batches
                    List<WitheringPoint> witheringRecords = new ArrayList<>();
                    List<WaitingPoint> waitingRecords = new ArrayList<>();

                    if (representative != null && representative.getProductionId() != null && !representative.getProductionId().isBlank()) {
                        List<String> subBatchIds = BatchIdUtils.splitSubBatchIds(representative.getProductionId());
                        if (!subBatchIds.isEmpty()) {
                            node.put("rolling", rollingPointRepo.findFirstByBatchId(subBatchIds.get(0)).orElse(null));
                        } else {
                            node.put("rolling", null);
                        }
                    } else {
                        node.put("rolling", null);
                    }

                    for (ProductionBatch pb : productionList) {
                        if (pb == null) continue;
                        String gateId = pb.getProductionId();
                        if (gateId == null || gateId.isBlank()) continue;
                        for (String subId : BatchIdUtils.splitSubBatchIds(gateId)) {
                            witheringPointRepo.findFirstByBatchId(subId).ifPresent(witheringRecords::add);
                            waitingPointRepo.findFirstByBatchId(subId).ifPresent(waitingRecords::add);
                        }
                    }

                    node.put("withering", witheringRecords.isEmpty() ? null : witheringRecords);
                    node.put("waiting", waitingRecords.isEmpty() ? null : waitingRecords);
                }
            } else {
                // FROM-REMNANTS case: keep the same shapes the template expects
                node.put("production", null);
                node.put("withering", null);
                node.put("waiting", null);
                node.put("farmerContributions", List.of());
                node.put("displayLotNumber", item.getBatchNumber());
            }

            traceTree.add(node);
        }

        model.addAttribute("traceTree", traceTree);
        return "master_trace_page";
    }

    @GetMapping("/api/stock/{id}/contributions")
    @ResponseBody
    public ResponseEntity<?> getStockLotFarmerContributions(@PathVariable Long id) {
        StockProduction lot = stockProductionRepo.findById(id).orElse(null);
        if (lot == null) {
            return ResponseEntity.notFound().build();
        }
        List<ProductionBatch> sourceBatches = resolveBatchesForStockLot(lot);
        return ResponseEntity.ok(contributionService.getLotContributionsByActualMadeTea(sourceBatches));
    }

    private List<ProductionBatch> resolveBatchesForStockLot(StockProduction lot) {
        if (lot == null) return List.of();
        List<ProductionBatch> linked = productionRepo.findAllByStockProductionId(lot.getId()).stream()
                .filter(b -> b != null && !"REJECTED".equals(b.getStatus()))
                .collect(Collectors.toList());
        if (!linked.isEmpty()) {
            return linked;
        }
        // Legacy fallback for lots created before stockProductionId existed
        List<ProductionBatch> resolved = new ArrayList<>();
        if (lot.getLotNumber() != null) {
            for (String sourceLot : lot.getLotNumber().split("\\s*\\+\\s*")) {
                List<ProductionBatch> list = productionRepo.findAllByLotNumber(sourceLot.trim());
                if (list != null) {
                    list.stream()
                            .filter(b -> b != null && !"REJECTED".equals(b.getStatus()))
                            .forEach(resolved::add);
                }
            }
        }
        return resolved;
    }

    @GetMapping("/api/production/{id}/contributions")
    @ResponseBody
    public ResponseEntity<?> getProductionBatchContributions(@PathVariable Long id) {
        // Try to find the production batch by id
        Optional<ProductionBatch> pbOpt = productionRepo.findById(id);
        if (pbOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        ProductionBatch pb = pbOpt.get();

        // Use the single production batch only so contributions are scaled to this batch's Actual Made Tea
        List<ProductionBatch> batches = List.of(pb);

        return ResponseEntity.ok(contributionService.getLotContributionsByActualMadeTea(batches));
    }
    @GetMapping("/mobile/drying_dashboard")
    public String showMobileDryingForm(HttpSession session, Model model) {
        if (session.getAttribute("username") == null) return "redirect:/login";

        List<ProductionBatch> activeDryingRecords = productionRepo.findAll();
        model.addAttribute("dryingRecords", activeDryingRecords);

        List<WitheringPoint> completedWithering = witheringPointRepo.findAll();
        model.addAttribute("witheredBatches", completedWithering);

        model.addAttribute("officers", Arrays.asList("Vipula"));
        return "Drying";
    }
    @PostMapping("/api/stock/update-status")
    @ResponseBody
    public ResponseEntity<?> updateStockStatus(@RequestParam Long id,
                                               @RequestParam String status,
                                               @RequestParam(required = false) String remark,
                                               HttpSession session) {
        if (session.getAttribute("username") == null) {
            return ResponseEntity.status(401).body(Map.of("success", false, "message", "Unauthorized"));
        }
        try {
            StockProduction lot = stockProductionRepo.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("Invalid lot ID: " + id));

            // ✅ FIX #4: Validate that sum of grades does NOT exceed total
            double gradeSum = (lot.getOp1() != null ? lot.getOp1() : 0) +
                    (lot.getOpa() != null ? lot.getOpa() : 0) +
                    (lot.getBop1() != null ? lot.getBop1() : 0) +
                    (lot.getPekoe() != null ? lot.getPekoe() : 0) +
                    (lot.getBop() != null ? lot.getBop() : 0) +
                    (lot.getBopf() != null ? lot.getBopf() : 0) +
                    (lot.getEb() != null ? lot.getEb() : 0) +
                    (lot.getFfsp() != null ? lot.getFfsp() : 0) +
                    (lot.getFfexs() != null ? lot.getFfexs() : 0) +
                    (lot.getBop1A() != null ? lot.getBop1A() : 0) +
                    (lot.getDust() != null ? lot.getDust() : 0) +
                    (lot.getBm() != null ? lot.getBm() : 0) +
                    (lot.getBp() != null ? lot.getBp() : 0) +
                    (lot.getRefusedTea() != null ? lot.getRefusedTea() : 0);

            double total = lot.getTotal() != null ? lot.getTotal() : 0;

            if (gradeSum > total) {
                return ResponseEntity.badRequest().body(Map.of(
                        "success", false,
                        "message", "Validation Error: Sum of tea grades (" + roundToTwoDecimals(gradeSum) + " kg) cannot exceed total (" + roundToTwoDecimals(total) + " kg)"
                ));
            }

            // If status is APPROVED, validate that pdfReportPath is not null
            if ("APPROVED".equals(status) && (lot.getPdfReportPath() == null || lot.getPdfReportPath().isEmpty())) {
                return ResponseEntity.badRequest().body(Map.of(
                        "success", false,
                        "message", "Lab Report PDF must be uploaded before approval"
                ));
            }

            lot.setStatus(status);
            if ("REJECTED".equals(status) && remark != null) {
                lot.setRejectNote(remark);
            }
            stockProductionRepo.save(lot);

            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "message", "Stock lot status updated to " + status,
                    "lotId", lot.getId(),
                    "status", lot.getStatus()
            ));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of(
                    "success", false,
                    "message", "Error: " + e.getMessage()
            ));
        }
    }
    @PostMapping("/stock-production/edit")
    public String editStockProduction(@ModelAttribute StockProduction editedStock, HttpSession session, RedirectAttributes ra) {
        if (session.getAttribute("username") == null) return "redirect:/login";
        StockProduction existing = stockProductionRepo.findById(editedStock.getId())
                .orElseThrow(() -> new IllegalArgumentException("Invalid stock ID: " + editedStock.getId()));

        // FIX (Issue 3 follow-up): existing.getTotal() is the lot's fixed ceiling —
        // set once at consolidation from the source batch(es)' Actual Made Tea, and
        // never recalculated here. Grade edits are additive (see below), but the
        // cumulative grade sum can never exceed this ceiling, otherwise Edit
        // Production could be submitted unlimited times to inflate stock beyond what
        // was actually produced (matches the same ceiling rule already enforced on
        // the Production tab's inline grade edits via Actual Made Tea).
        double ceiling = nz(existing.getTotal());

        double newOp1 = roundToTwoDecimals(nz(existing.getOp1()) + nz(editedStock.getOp1()));
        double newOp = roundToTwoDecimals(nz(existing.getOp()) + nz(editedStock.getOp()));
        double newOpa = roundToTwoDecimals(nz(existing.getOpa()) + nz(editedStock.getOpa()));
        double newBop1 = roundToTwoDecimals(nz(existing.getBop1()) + nz(editedStock.getBop1()));
        double newPekoe = roundToTwoDecimals(nz(existing.getPekoe()) + nz(editedStock.getPekoe()));
        double newBop = roundToTwoDecimals(nz(existing.getBop()) + nz(editedStock.getBop()));
        double newBopf = roundToTwoDecimals(nz(existing.getBopf()) + nz(editedStock.getBopf()));
        double newEb = roundToTwoDecimals(nz(existing.getEb()) + nz(editedStock.getEb()));
        double newFfsp = roundToTwoDecimals(nz(existing.getFfsp()) + nz(editedStock.getFfsp()));
        double newFfexs = roundToTwoDecimals(nz(existing.getFfexs()) + nz(editedStock.getFfexs()));
        double newBop1A = roundToTwoDecimals(nz(existing.getBop1A()) + nz(editedStock.getBop1A()));
        double newDust = roundToTwoDecimals(nz(existing.getDust()) + nz(editedStock.getDust()));
        double newBm = roundToTwoDecimals(nz(existing.getBm()) + nz(editedStock.getBm()));
        double newBp = roundToTwoDecimals(nz(existing.getBp()) + nz(editedStock.getBp()));
        double newRefused = roundToTwoDecimals(nz(existing.getRefusedTea()) + nz(editedStock.getRefusedTea()));

        double newGradeSum = roundToTwoDecimals(newOp1 + newOp + newOpa + newBop1 + newPekoe + newBop + newBopf +
                newEb + newFfsp + newFfexs + newBop1A + newDust + newBm + newBp + newRefused);

        if (ceiling > 0 && newGradeSum > ceiling) {
            ra.addFlashAttribute("error", "Sum of tea grades (" + newGradeSum + " kg) cannot exceed this lot's total capacity (" + ceiling + " kg).");
            return "redirect:/stock-production";
        }

        existing.setOp1(newOp1);
        existing.setOp(newOp);
        existing.setOpa(newOpa);
        existing.setBop1(newBop1);
        existing.setPekoe(newPekoe);
        existing.setBop(newBop);
        existing.setBopf(newBopf);
        existing.setEb(newEb);
        existing.setFfsp(newFfsp);
        existing.setFfexs(newFfexs);
        existing.setBop1A(newBop1A);
        existing.setDust(newDust);
        existing.setBm(newBm);
        existing.setBp(newBp);
        existing.setRefusedTea(newRefused);

        // Not Tested / Tested quantities stay as direct overwrites (unchanged) — these
        // reflect current lab-testing state, not cumulative grade stock.
        existing.setNotTestedQty(editedStock.getNotTestedQty());
        existing.setTestedQty(editedStock.getTestedQty());

        // total is NOT recalculated here — it's the fixed ceiling set at consolidation
        // (or by resyncStockProductionLot() if the batch is later rejected). Grade
        // breakdown edits only redistribute within that ceiling, never change it.
        stockProductionRepo.save(existing);

        return "redirect:/stock-production?success=edited";
    }
    @PostMapping("/mobile/drying/save")
    public String saveMobileDryingRecord(@RequestParam Map<String, String> allParams, HttpSession session) {
        if (session.getAttribute("username") == null) return "redirect:/login";

        String batchId = allParams.get("batchId");
        List<ProductionBatch> matches = productionRepo.findAllByLotNumber(batchId);
        ProductionBatch batchToSave = (matches != null && !matches.isEmpty())
                ? matches.stream().max(Comparator.comparing(p -> p.getId() != null ? p.getId() : 0L)).orElse(new ProductionBatch())
                : new ProductionBatch();

        batchToSave.setLotNumber(batchId);

        // ✅ FIX #3: ONLY set production date on first save
        // Never overwrite existing production date
        if (batchToSave.getProductionDate() == null) {
            // FIX (Issue 5): batchId here may be a "+"-joined combined ID from a
            // multi-batch Withering submission. WaitingPoint rows are always stored
            // individually, so an exact-match lookup on the joined string returns
            // nothing. Split on "+" and query each sub-batch, same pattern used in
            // showProductionPage().
            List<WaitingPoint> gateRecords = new ArrayList<>();
            if (batchId != null && !batchId.isBlank()) {
                for (String trimmedSubId : BatchIdUtils.splitSubBatchIds(batchId)) {
                    List<WaitingPoint> subRecords = waitingPointRepo.findByBatchId(trimmedSubId);
                    if (subRecords != null) {
                        gateRecords.addAll(subRecords);
                    }
                }
            }

            Optional<LocalDate> earliestWeighingDate = gateRecords.stream()
                    .map(WaitingPoint::getDate)
                    .filter(Objects::nonNull)
                    .min(LocalDate::compareTo);

            batchToSave.setProductionDate(earliestWeighingDate.orElse(LocalDate.now()));
        }

        String finalOfficer = allParams.get("officerName");
        if ("Other".equals(finalOfficer)) {
            finalOfficer = allParams.get("customOfficerName");
        }
        batchToSave.setDryingOfficer(finalOfficer != null ? finalOfficer.trim() : "Unknown");

        if (allParams.containsKey("temperature") && !allParams.get("temperature").isEmpty()) {
            try { batchToSave.setTemperature(Double.parseDouble(allParams.get("temperature").trim())); } catch (NumberFormatException ignored) {}
        }
        if (allParams.containsKey("moistureContent") && !allParams.get("moistureContent").isEmpty()) {
            try { batchToSave.setMoistureContent(Double.parseDouble(allParams.get("moistureContent").trim())); } catch (NumberFormatException ignored) {}
        }

        batchToSave.setStatus("DRYING");
        // ✅ NEW: Set drying date to today when drying record is created/updated
        if (batchToSave.getDryingDate() == null) {
            batchToSave.setDryingDate(LocalDate.now());
        }

        productionRepo.save(batchToSave);
        return "redirect:/mobile/drying_dashboard?success";
    }
}