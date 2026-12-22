package com.lumileaf.lumi.controller;

import com.lumileaf.lumi.model.Supplier;
import com.lumileaf.lumi.repository.SupplierRepository;
import jakarta.servlet.http.HttpSession;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.http.ResponseEntity;
import java.util.HashMap;
import java.util.Map;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.http.ResponseEntity;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

@Controller
public class SupplierPageController {

    private final SupplierRepository supplierRepository;
    private final String UPLOAD_DIR = "./uploads/";

    @org.springframework.beans.factory.annotation.Value("${azure.storage.connection-string}")
    private String blobConnectionString;

    @org.springframework.beans.factory.annotation.Value("${azure.storage.container-name}")
    private String blobContainerName;

    private String generateSasUrl(String plainBlobUrl) {
        if (plainBlobUrl == null || plainBlobUrl.isBlank()) return plainBlobUrl;
        if (blobConnectionString == null || blobConnectionString.isBlank()) return plainBlobUrl;
        if (!plainBlobUrl.startsWith("http://") && !plainBlobUrl.startsWith("https://")) {
            return plainBlobUrl;
        }
        try {
            // Strip any existing query string (e.g. an old SAS token) and extract the blob path
            String urlWithoutQuery = plainBlobUrl.split("\\?", 2)[0];
            String path = java.net.URI.create(urlWithoutQuery).getRawPath();
            String containerPrefix = "/" + blobContainerName + "/";
            String rawBlobName;
            int idx = path != null ? path.indexOf(containerPrefix) : -1;
            if (idx >= 0) {
                rawBlobName = path.substring(idx + containerPrefix.length());
            } else {
                rawBlobName = urlWithoutQuery.substring(urlWithoutQuery.lastIndexOf('/') + 1);
            }
            String blobName = java.net.URLDecoder.decode(rawBlobName, StandardCharsets.UTF_8);

            com.azure.storage.blob.BlobServiceClient blobServiceClient = new com.azure.storage.blob.BlobServiceClientBuilder()
                    .connectionString(blobConnectionString)
                    .buildClient();
            com.azure.storage.blob.BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(blobContainerName);
            com.azure.storage.blob.BlobClient blobClient = containerClient.getBlobClient(blobName);
            com.azure.storage.blob.sas.BlobSasPermission permission = new com.azure.storage.blob.sas.BlobSasPermission().setReadPermission(true);
            com.azure.storage.blob.sas.BlobServiceSasSignatureValues sasValues =
                    new com.azure.storage.blob.sas.BlobServiceSasSignatureValues(
                            java.time.OffsetDateTime.now().plusHours(24), permission);
            String sasToken = blobClient.generateSas(sasValues);
            return blobClient.getBlobUrl() + "?" + sasToken;
        } catch (Exception e) {
            return plainBlobUrl; // fall back to plain URL if SAS generation fails
        }
    }

    public SupplierPageController(SupplierRepository supplierRepository) {
        this.supplierRepository = supplierRepository;
    }

    @GetMapping("/supplier")
    public String supplierPage(HttpSession session, Model model) {
        if (session.getAttribute("username") == null) return "redirect:/login";
        List<Supplier> allSuppliers = supplierRepository.findAll();

        List<Supplier> activeSuppliers = allSuppliers.stream()
                .filter(s -> s.getStatus() == null || !s.getStatus().equals("DELETED"))
                .collect(Collectors.toList());

        List<Supplier> deletedSuppliers = allSuppliers.stream()
                .filter(s -> "DELETED".equals(s.getStatus()))
                .collect(Collectors.toList());

        model.addAttribute("activeSuppliers", activeSuppliers);
        model.addAttribute("deletedSuppliers", deletedSuppliers);
        return "supplier";
    }


    @GetMapping("/api/supplier/{supplierId}/detail")
    @ResponseBody
    public ResponseEntity<?> getSupplierDetail(@PathVariable String supplierId) {
        String normalizedId = supplierId != null ? supplierId.trim() : "";
        if (normalizedId.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Supplier ID is required"));
        }
        Optional<Supplier> supplierOpt = supplierRepository.findActiveBySupplierId(normalizedId);
        if (supplierOpt.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error", "Supplier not found"));
        }
        Supplier s = supplierOpt.get();
        Map<String, Object> detail = new HashMap<>();
        detail.put("supplierId", s.getSupplierId());
        detail.put("name", s.getName());
        detail.put("section", s.getSection());
        detail.put("photoUrl", generateSasUrl(s.getPhotoUrl()));
        detail.put("landPhotoUrl", generateSasUrl(s.getLandPhotoUrl()));
        detail.put("latitude", s.getLatitude());
        detail.put("longitude", s.getLongitude());
        return ResponseEntity.ok(detail);
    }

    @PostMapping("/api/supplier/{supplierId}/upload-photo")
    @ResponseBody
    public ResponseEntity<?> uploadFarmerPhoto(@PathVariable String supplierId, @RequestParam("file") MultipartFile file, HttpSession session) {
        if (session.getAttribute("username") == null) return ResponseEntity.status(401).body(Map.of("success", false, "message", "Unauthorized"));
        return handlePhotoUpload(supplierId, file, false);
    }

    @PostMapping("/api/supplier/{supplierId}/upload-land-photo")
    @ResponseBody
    public ResponseEntity<?> uploadLandPhoto(@PathVariable String supplierId, @RequestParam("file") MultipartFile file, HttpSession session) {
        if (session.getAttribute("username") == null) return ResponseEntity.status(401).body(Map.of("success", false, "message", "Unauthorized"));
        return handlePhotoUpload(supplierId, file, true);
    }


    private ResponseEntity<?> handlePhotoUpload(String supplierId, MultipartFile file, boolean isLandPhoto) {
        Optional<Supplier> supplierOpt = supplierRepository.findActiveBySupplierId(supplierId);
        if (supplierOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        if (file.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "No file selected"));
        }

        String contentType = file.getContentType();
        if (contentType == null || (!contentType.equals("image/png") && !contentType.equals("image/jpeg"))) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "Only PNG or JPG images are allowed"));
        }

        if (blobConnectionString == null || blobConnectionString.isBlank()) {
            return ResponseEntity.status(503).body(Map.of("success", false, "message", "Photo storage is not configured yet."));
        }

        try {
            String extension = contentType.equals("image/png") ? ".png" : ".jpg";
            String safeSupplierId = supplierId != null ? supplierId.trim().replaceAll("[^a-zA-Z0-9._-]", "_") : "unknown";
            String fileName = "supplier_" + safeSupplierId + "_" + (isLandPhoto ? "land_" : "photo_")
                    + System.currentTimeMillis() + extension;

            com.azure.storage.blob.BlobServiceClient blobServiceClient = new com.azure.storage.blob.BlobServiceClientBuilder()
                    .connectionString(blobConnectionString)
                    .buildClient();
            com.azure.storage.blob.BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(blobContainerName);
            com.azure.storage.blob.BlobClient blobClient = containerClient.getBlobClient(fileName);

            blobClient.upload(file.getInputStream(), file.getSize(), true);

            Supplier s = supplierOpt.get();
            String publicPath = blobClient.getBlobUrl();
            if (isLandPhoto) {
                s.setLandPhotoUrl(publicPath);
            } else {
                s.setPhotoUrl(publicPath);
            }
            supplierRepository.save(s);

            return ResponseEntity.ok(Map.of("success", true, "url", generateSasUrl(publicPath)));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "Upload failed: " + e.getMessage()));
        }
    }

    @PostMapping("/supplier/save")
    public String saveSupplier(@ModelAttribute Supplier supplier, HttpSession session) {
        if (session.getAttribute("username") == null) return "redirect:/login";
        // after
        Optional<Supplier> existingSupplier = supplierRepository.findActiveBySupplierId(supplier.getSupplierId());
        if (existingSupplier.isEmpty()
                && supplierRepository.existsBySupplierIdAndStatus(supplier.getSupplierId(), "DELETED")) {
            return "redirect:/supplier?error=duplicate_id";
        }

        if (existingSupplier.isPresent()) {
            if (supplier.getId() == null || !existingSupplier.get().getId().equals(supplier.getId())) {
                return "redirect:/supplier?error=duplicate_id";
            }
        }

        if (supplier.getId() != null) {
            Supplier current = supplierRepository.findById(supplier.getId()).orElse(null);
            if (current != null) {
                supplier.setStatus(current.getStatus());
                supplier.setPhotoUrl(current.getPhotoUrl());
                supplier.setLandPhotoUrl(current.getLandPhotoUrl());
            } else {
                supplier.setStatus("ACTIVE");
            }
        } else {
            supplier.setStatus("ACTIVE");
        }

        supplierRepository.save(supplier);
        return "redirect:/supplier?success=true";
    }

    // --- NEW FEATURE: CSV FILE UPLOAD LOGIC ---
    @PostMapping("/supplier/upload")
    public String uploadCSV(@RequestParam("file") MultipartFile file, HttpSession session, Model model) {
        if (session.getAttribute("username") == null) return "redirect:/login";
        if (file.isEmpty()) {
            return "redirect:/supplier?error=empty_file";
        }

        try (BufferedReader br = new BufferedReader(new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            boolean isHeader = true;

            while ((line = br.readLine()) != null) {
                // CSV එකේ line එක comma වලින් වෙන් කර ගන්නවා
                String[] data = line.split(",");

                // Header line එක අතහැරලා දාන්න
                if (isHeader) {
                    isHeader = false;
                    continue;
                }

                // Data row එකේ අවම වශයෙන් Famer ID (index 1) සහ Route (index 2) තියෙන්න ඕනේ
                if (data.length >= 3) {
                    String farmerId = data[1].trim();
                    String routeName = data[2].trim();

                    if (!farmerId.isEmpty()) {

                        // after
                        Optional<Supplier> existing = supplierRepository.findActiveBySupplierId(farmerId);
                        if (existing.isEmpty() && supplierRepository.existsBySupplierIdAndStatus(farmerId, "DELETED")) {
                            continue; // deleted ID is never reused
                        }

                        if (existing.isEmpty()) {
                            Supplier newSupplier = new Supplier();
                            newSupplier.setSupplierId(farmerId);
                            newSupplier.setSection(routeName);


                            newSupplier.setName("Farmer - " + farmerId);
                            newSupplier.setContact("");
                            newSupplier.setStatus("ACTIVE");

                            supplierRepository.save(newSupplier);
                        } else {

                            Supplier existingSupplier = existing.get();
                            if(existingSupplier.getSection() == null || !existingSupplier.getSection().equals(routeName)){
                                existingSupplier.setSection(routeName);
                                supplierRepository.save(existingSupplier);
                            }
                        }
                    }
                }
            }
            return "redirect:/supplier?upload_success=true";

        } catch (Exception e) {
            e.printStackTrace();
            return "redirect:/supplier?error=upload_failed";
        }
    }

    @GetMapping("/supplier/delete/{id}")
    public String deleteSupplier(@PathVariable Long id, HttpSession session) {
        if (session.getAttribute("username") == null) return "redirect:/login";
        Supplier supplier = supplierRepository.findById(id).orElse(null);
        if (supplier != null) {
            supplier.setStatus("DELETED");
            supplierRepository.save(supplier);
        }
        return "redirect:/supplier?deleted=true";
    }

    @GetMapping("/suppliers/by-section/{section}")
    @ResponseBody
    public List<Supplier> getSuppliersBySection(@PathVariable String section) {
        return supplierRepository.findBySection(section).stream()
                .filter(s -> s.getStatus() == null || !s.getStatus().equals("DELETED"))
                .collect(Collectors.toList());
    }
}