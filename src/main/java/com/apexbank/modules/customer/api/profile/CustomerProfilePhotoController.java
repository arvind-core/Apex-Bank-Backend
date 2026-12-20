package com.apexbank.modules.customer.api.profile;

import com.apexbank.modules.customer.application.photo.ProfilePhotoAccess;
import com.apexbank.modules.customer.application.photo.ProfilePhotoAccess.Metadata;
import com.apexbank.modules.customer.application.photo.ProfilePhotoLifecycle;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.concurrent.Semaphore;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(CustomerProfileController.HttpEnabled.class)
@RequiredArgsConstructor
class CustomerProfilePhotoController {
    private static final String PHOTO = "/api/v1/customers/me/profile-photo";
    private final Semaphore uploads = new Semaphore(4);
    private final ProfilePhotoLifecycle lifecycle;
    private final ProfilePhotoAccess access;

    @PostMapping(path = PHOTO, consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Metadata> create(@AuthenticationPrincipal AuthenticatedIdentity viewer, HttpServletRequest request) {
        return write(viewer, request, true);
    }

    @PutMapping(path = PHOTO, consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Metadata> replace(@AuthenticationPrincipal AuthenticatedIdentity viewer, HttpServletRequest request) {
        return write(viewer, request, false);
    }

    @DeleteMapping(path = PHOTO)
    ResponseEntity<Void> remove(@AuthenticationPrincipal AuthenticatedIdentity viewer, HttpServletRequest request) {
        String key = ProfilePhotoMultipart.key(request, false);
        try {
            if (request.getContentLengthLong() > 0 || request.getInputStream().read() != -1
                    || request.getQueryString() != null) {
                throw invalidDelete();
            }
        } catch (IOException invalid) {
            throw invalidDelete();
        }
        lifecycle.remove(viewer, key);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping(path = ProfilePhotoAccess.VIEW_ROOT + "{token}")
    ResponseEntity<byte[]> view(@AuthenticationPrincipal AuthenticatedIdentity viewer, @PathVariable String token) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_JPEG)
                .header("X-Content-Type-Options", "nosniff").body(access.view(viewer, token));
    }

    private ResponseEntity<Metadata> write(AuthenticatedIdentity viewer, HttpServletRequest request, boolean create) {
        String key = ProfilePhotoMultipart.key(request, true);
        if (!uploads.tryAcquire()) {
            throw new ApexBankException("PROFILE_PHOTO_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Profile photo processing is temporarily unavailable.");
        }
        ProfilePhotoLifecycle.Result result;
        try {
            var photo = ProfilePhotoMultipart.photo(request);
            result = lifecycle.upload(viewer, create, key, photo.stream(), photo.mediaType());
        } finally {
            uploads.release();
        }
        return ResponseEntity.status(create ? HttpStatus.CREATED : HttpStatus.OK).cacheControl(CacheControl.noStore())
                .body(access.written(viewer, result));
    }

    private static ApexBankException invalidDelete() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST,
                "Profile photo removal does not accept a request body or query parameters.");
    }
}
