package com.nyberg.notifications.messaging;

import com.nyberg.notifications.email.EmailProviderConfigService;
import com.nyberg.notifications.email.EmailSendRequest;
import com.nyberg.notifications.email.EmailSendService;
import com.nyberg.notifications.notification.dto.InAppNotificationRequest;
import com.nyberg.notifications.notification.service.NotificationService;
import com.nyberg.notifications.tenant.OrganizationContext;
import com.nyberg.notifications.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserLifecycleEventHandler {

    private final ProcessedEventRepository processedEventRepository;
    private final NotificationService notificationService;
    private final EmailSendService emailSendService;
    private final EmailProviderConfigService emailProviderConfigService;

    /**
     * Who the emails speak for. custom is true when the org set a brandName
     * (e.g. "Claritas Classical Community"); then byz-front paths such as
     * Security → Devices are left out, since that org's users have their own app.
     */
    private record Brand(String name, boolean custom) {
        String html() {
            return escapeHtml(name);
        }
    }

    private Brand brand(UserLifecycleEvent event) {
        try {
            String name = emailProviderConfigService.brandName(event.organizationId());
            if (name != null) return new Brand(name, true);
        } catch (Exception e) {
            log.warn("Brand lookup failed orgId={}: {}", event.organizationId(), e.toString());
        }
        return new Brand("Byzantine", false);
    }

    @Transactional
    public void handle(UserLifecycleEvent event) {
        if (event.eventId() == null || event.type() == null) {
            log.warn("Ignoring malformed user lifecycle event (missing eventId or type)");
            return;
        }

        if (processedEventRepository.existsById(event.eventId())) {
            log.info("Skipping already-processed eventId={} type={}", event.eventId(), event.type());
            return;
        }

        if (UserLifecycleEvent.TYPE_USER_REGISTERED.equals(event.type())) {
            handleUserRegistered(event);
        } else if (UserLifecycleEvent.TYPE_PASSWORD_RESET_REQUESTED.equals(event.type())) {
            handlePasswordResetRequested(event);
        } else if (UserLifecycleEvent.TYPE_DEVICE_REGISTERED.equals(event.type())) {
            handleDeviceRegistered(event);
        } else if (UserLifecycleEvent.TYPE_DEVICE_REVOKED.equals(event.type())) {
            handleDeviceRevoked(event);
        } else {
            log.info("Ignoring unknown user lifecycle type={} eventId={}", event.type(), event.eventId());
        }

        processedEventRepository.save(ProcessedEvent.builder()
                .eventId(event.eventId())
                .eventType(event.type())
                .build());
    }

    private void handleUserRegistered(UserLifecycleEvent event) {
        if (event.userId() == null || event.organizationId() == null) {
            throw new IllegalArgumentException("user.registered requires userId and organizationId");
        }

        String display = (event.displayName() != null && !event.displayName().isBlank())
                ? event.displayName().trim()
                : "there";

        Brand brand = brand(event);

        // In-app welcome (always attempted).
        OrganizationContext.set(event.organizationId());
        TenantContext.set(event.tenantId());
        try {
            notificationService.createInApp(new InAppNotificationRequest(
                    event.organizationId(),
                    event.userId(),
                    "Welcome to " + brand.name(),
                    brand.custom()
                            ? "Welcome, " + display + "! Your account is ready."
                            : "Welcome, " + display + "! Your account is ready. Explore the platform and complete your profile when you can.",
                    "/app/me",
                    Map.of(
                            "eventId", event.eventId().toString(),
                            "type", event.type()
                    ),
                    "normal",
                    "byz.iam.user"
            ));
            log.info("In-app welcome created userId={} orgId={}", event.userId(), event.organizationId());
        } catch (Exception e) {
            log.warn("In-app welcome failed userId={} eventId={}: {}",
                    event.userId(), event.eventId(), e.toString());
        } finally {
            OrganizationContext.clear();
            TenantContext.clear();
        }

        // Email welcome (needs org email provider in Admin, e.g. SendGrid).
        sendWelcomeEmailBestEffort(event, display, brand);
    }

    private void handleDeviceRegistered(UserLifecycleEvent event) {
        if (event.userId() == null || event.organizationId() == null) {
            throw new IllegalArgumentException("device.registered requires userId and organizationId");
        }

        String label = (event.deviceLabel() != null && !event.deviceLabel().isBlank())
                ? event.deviceLabel().trim()
                : "A new device";
        String ipPart = (event.deviceIp() != null && !event.deviceIp().isBlank())
                ? " (IP " + event.deviceIp().trim() + ")"
                : "";
        Brand brand = brand(event);
        String body = label + " was added to your account" + ipPart
                + (brand.custom()
                ? ". If this wasn't you, change your password."
                : ". If this wasn't you, review and revoke it under Security → Devices.");

        OrganizationContext.set(event.organizationId());
        TenantContext.set(event.tenantId());
        try {
            notificationService.createInApp(new InAppNotificationRequest(
                    event.organizationId(),
                    event.userId(),
                    "New device signed in",
                    body,
                    "/app/security/devices",
                    Map.of(
                            "eventId", event.eventId().toString(),
                            "type", event.type(),
                            "deviceId", event.deviceId() != null ? event.deviceId().toString() : ""
                    ),
                    "high",
                    "byz.iam.device"
            ));
            log.info("In-app new-device notice created userId={} deviceId={}",
                    event.userId(), event.deviceId());
        } catch (Exception e) {
            log.warn("In-app new-device notice failed userId={} eventId={}: {}",
                    event.userId(), event.eventId(), e.toString());
        } finally {
            OrganizationContext.clear();
            TenantContext.clear();
        }

        sendNewDeviceEmailBestEffort(event, label, brand);
    }

    private void sendNewDeviceEmailBestEffort(UserLifecycleEvent event, String label, Brand brand) {
        if (event.email() == null || event.email().isBlank()) {
            log.warn("New-device email skipped — no email on eventId={}", event.eventId());
            return;
        }
        String display = (event.displayName() != null && !event.displayName().isBlank())
                ? event.displayName().trim()
                : "there";
        String safeLabel = escapeHtml(label);
        String safeIp = (event.deviceIp() != null && !event.deviceIp().isBlank())
                ? escapeHtml(event.deviceIp().trim())
                : null;
        String html = ""
                + "<div style=\"font-family:Helvetica,Arial,sans-serif;line-height:1.5;color:#151A20;\">"
                + "<p>Hi " + escapeHtml(display) + ",</p>"
                + "<p>A new device signed in to your <strong>" + brand.html() + "</strong> account.</p>"
                + "<p><strong>" + safeLabel + "</strong>"
                + (safeIp != null ? "<br/>IP: " + safeIp : "")
                + "</p>"
                + (brand.custom()
                ? "<p>If this was you, you can ignore this message. If not, change your password right away.</p>"
                : "<p>If this was you, you can ignore this message. If not, sign in and revoke the device under "
                + "<strong>Security → Devices</strong> (path <code>/app/security/devices</code>).</p>")
                + "<p style=\"margin-top:24px;color:#5C6874;font-size:13px;\">— The " + brand.html() + " team</p>"
                + "</div>";
        try {
            emailSendService.send(new EmailSendRequest(
                    event.organizationId(),
                    event.email(),
                    display,
                    "New device signed in to your account",
                    html,
                    event.userId(),
                    event.tenantId(),
                    "byz.iam.device",
                    "high"
            ));
            log.info("New-device email sent userId={} to={}", event.userId(), event.email());
        } catch (Exception e) {
            log.warn("New-device email skipped for userId={} eventId={} (configure org SendGrid in Admin): {}",
                    event.userId(), event.eventId(), e.toString());
        }
    }

    private void handleDeviceRevoked(UserLifecycleEvent event) {
        if (event.userId() == null || event.organizationId() == null) {
            throw new IllegalArgumentException("device.revoked requires userId and organizationId");
        }

        String label = (event.deviceLabel() != null && !event.deviceLabel().isBlank())
                ? event.deviceLabel().trim()
                : "A device";
        String ipPart = (event.deviceIp() != null && !event.deviceIp().isBlank())
                ? " (IP " + event.deviceIp().trim() + ")"
                : "";
        Brand brand = brand(event);
        String body = label + " was revoked and signed out" + ipPart
                + (brand.custom()
                ? ". If you did not do this, change your password."
                : ". If you did not do this, review your remaining devices under Security → Devices.");

        OrganizationContext.set(event.organizationId());
        TenantContext.set(event.tenantId());
        try {
            notificationService.createInApp(new InAppNotificationRequest(
                    event.organizationId(),
                    event.userId(),
                    "Device revoked",
                    body,
                    "/app/security/devices",
                    Map.of(
                            "eventId", event.eventId().toString(),
                            "type", event.type(),
                            "deviceId", event.deviceId() != null ? event.deviceId().toString() : ""
                    ),
                    "high",
                    "byz.iam.device"
            ));
            log.info("In-app device-revoked notice created userId={} deviceId={}",
                    event.userId(), event.deviceId());
        } catch (Exception e) {
            log.warn("In-app device-revoked notice failed userId={} eventId={}: {}",
                    event.userId(), event.eventId(), e.toString());
        } finally {
            OrganizationContext.clear();
            TenantContext.clear();
        }

        sendDeviceRevokedEmailBestEffort(event, label, brand);
    }

    private void sendDeviceRevokedEmailBestEffort(UserLifecycleEvent event, String label, Brand brand) {
        if (event.email() == null || event.email().isBlank()) {
            log.warn("Device-revoked email skipped — no email on eventId={}", event.eventId());
            return;
        }
        String display = (event.displayName() != null && !event.displayName().isBlank())
                ? event.displayName().trim()
                : "there";
        String safeLabel = escapeHtml(label);
        String safeIp = (event.deviceIp() != null && !event.deviceIp().isBlank())
                ? escapeHtml(event.deviceIp().trim())
                : null;
        String html = ""
                + "<div style=\"font-family:Helvetica,Arial,sans-serif;line-height:1.5;color:#151A20;\">"
                + "<p>Hi " + escapeHtml(display) + ",</p>"
                + "<p>A device was revoked on your <strong>" + brand.html() + "</strong> account and signed out.</p>"
                + "<p><strong>" + safeLabel + "</strong>"
                + (safeIp != null ? "<br/>IP: " + safeIp : "")
                + "</p>"
                + (brand.custom()
                ? "<p>If you did this, no further action is needed. If not, change your password right away.</p>"
                : "<p>If you did this, no further action is needed. If not, sign in and review your devices under "
                + "<strong>Security → Devices</strong> (path <code>/app/security/devices</code>).</p>")
                + "<p style=\"margin-top:24px;color:#5C6874;font-size:13px;\">— The " + brand.html() + " team</p>"
                + "</div>";
        try {
            emailSendService.send(new EmailSendRequest(
                    event.organizationId(),
                    event.email(),
                    display,
                    "A device was revoked on your account",
                    html,
                    event.userId(),
                    event.tenantId(),
                    "byz.iam.device",
                    "high"
            ));
            log.info("Device-revoked email sent userId={} to={}", event.userId(), event.email());
        } catch (Exception e) {
            log.warn("Device-revoked email skipped for userId={} eventId={} (configure org SendGrid in Admin): {}",
                    event.userId(), event.eventId(), e.toString());
        }
    }

    private void handlePasswordResetRequested(UserLifecycleEvent event) {
        if (event.userId() == null || event.organizationId() == null) {
            throw new IllegalArgumentException("user.password_reset_requested requires userId and organizationId");
        }
        if (event.email() == null || event.email().isBlank() || event.resetUrl() == null || event.resetUrl().isBlank()) {
            log.warn("Password reset email skipped — missing email or resetUrl eventId={}", event.eventId());
            return;
        }

        String display = (event.displayName() != null && !event.displayName().isBlank())
                ? event.displayName().trim()
                : "there";
        String safeUrl = escapeHtml(event.resetUrl());
        Brand brand = brand(event);

        try {
            emailSendService.send(new EmailSendRequest(
                    event.organizationId(),
                    event.email(),
                    display,
                    passwordResetSubject(brand),
                    passwordResetHtml(brand, display, safeUrl),
                    event.userId(),
                    event.tenantId(),
                    "byz.iam.password-reset",
                    "normal"
            ));
        } catch (Exception e) {
            log.warn("Password reset email skipped for userId={} eventId={}: {}",
                    event.userId(), event.eventId(), e.toString());
        }
    }

    private void sendWelcomeEmailBestEffort(UserLifecycleEvent event, String display, Brand brand) {
        if (event.email() == null || event.email().isBlank()) {
            log.warn("Welcome email skipped — no email on eventId={}", event.eventId());
            return;
        }
        String safeName = escapeHtml(display);
        String html = ""
                + "<div style=\"font-family:Helvetica,Arial,sans-serif;line-height:1.5;color:#151A20;\">"
                + "<p>Hi " + safeName + ",</p>"
                + "<p>Welcome to <strong>" + brand.html() + "</strong>. Your account is ready.</p>"
                + (brand.custom()
                ? "<p>You can sign in anytime.</p>"
                : "<p>Sign in anytime to access your workspace and stay on top of what matters.</p>")
                + "<p style=\"margin-top:24px;color:#5C6874;font-size:13px;\">— The " + brand.html() + " team</p>"
                + "</div>";
        try {
            emailSendService.send(new EmailSendRequest(
                    event.organizationId(),
                    event.email(),
                    display,
                    "Welcome to " + brand.name(),
                    html,
                    event.userId(),
                    event.tenantId(),
                    "byz.iam.welcome",
                    "normal"
            ));
            log.info("Welcome email sent userId={} to={}", event.userId(), event.email());
        } catch (Exception e) {
            log.warn("Welcome email skipped for userId={} eventId={} (configure org SendGrid in Admin): {}",
                    event.userId(), event.eventId(), e.toString());
        }
    }

    /** Swell sets brandName to "Swell". Other orgs keep the plain reset mail. */
    private static boolean swellBrand(Brand brand) {
        return brand.custom() && "Swell".equals(brand.name());
    }

    private static String passwordResetSubject(Brand brand) {
        return swellBrand(brand) ? "Reset your Swell password" : "Reset your password";
    }

    private static String passwordResetHtml(Brand brand, String display, String safeUrl) {
        if (!swellBrand(brand)) {
            return "<p>Hi " + escapeHtml(display) + ",</p>"
                    + "<p>We received a request to reset your " + brand.html() + " password.</p>"
                    + "<p><a href=\"" + safeUrl + "\">Reset password</a></p>"
                    + "<p>This link expires in one hour. If you did not request a reset, you can ignore this email.</p>"
                    + "<p style=\"color:#888;font-size:12px;word-break:break-all;\">" + safeUrl + "</p>";
        }
        String name = escapeHtml(display);
        return ""
                + "<div style=\"margin:0;padding:0;background:#f7f5f1;\">"
                + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"background:#f7f5f1;\">"
                + "<tr><td align=\"center\" style=\"padding:32px 16px;\">"
                + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"max-width:480px;background:#ffffff;border-radius:16px;\">"
                + "<tr><td style=\"height:8px;background:#0e6b64;font-size:0;line-height:0;\">&nbsp;</td></tr>"
                + "<tr><td align=\"center\" style=\"padding:28px 32px 0;\">"
                + "<img src=\"https://swellswim.dev/brand/swell-logo.jpg\" width=\"72\" height=\"72\" alt=\"Swell Swim School\" style=\"display:block;border:0;border-radius:36px;\">"
                + "</td></tr>"
                + "<tr><td align=\"center\" style=\"padding:16px 32px 0;font-family:Georgia,'Times New Roman',serif;font-size:28px;line-height:1.2;color:#10283d;\">"
                + "Reset your password"
                + "</td></tr>"
                + "<tr><td style=\"padding:18px 32px 0;font-family:Helvetica,Arial,sans-serif;font-size:16px;line-height:1.5;color:#10283d;\">"
                + "Hi " + name + ","
                + "</td></tr>"
                + "<tr><td style=\"padding:8px 32px 0;font-family:Helvetica,Arial,sans-serif;font-size:16px;line-height:1.5;color:#4d6474;\">"
                + "We received a request to reset your Swell Swim School password. This link expires in one hour."
                + "</td></tr>"
                + "<tr><td align=\"center\" style=\"padding:24px 32px;\">"
                + "<a href=\"" + safeUrl + "\" style=\"display:inline-block;background:#0e6b64;color:#ffffff;font-family:Helvetica,Arial,sans-serif;font-size:16px;font-weight:bold;text-decoration:none;padding:12px 22px;border-radius:999px;\">Reset password</a>"
                + "</td></tr>"
                + "<tr><td style=\"padding:0 32px 8px;font-family:Helvetica,Arial,sans-serif;font-size:14px;line-height:1.5;color:#4d6474;\">"
                + "If you did not request a reset, you can ignore this email."
                + "</td></tr>"
                + "<tr><td style=\"padding:0 32px 24px;font-family:Helvetica,Arial,sans-serif;font-size:12px;line-height:1.45;color:#4d6474;word-break:break-all;\">"
                + safeUrl
                + "</td></tr>"
                + "<tr><td style=\"padding:16px 32px 20px;background:#d7f4ee;font-family:Helvetica,Arial,sans-serif;font-size:13px;line-height:1.45;color:#10283d;\">"
                + "Swell Swim School · Fresno<br>"
                + "<a href=\"mailto:Registration@swellswim.com\" style=\"color:#0e6b64;text-decoration:none;\">Registration@swellswim.com</a>"
                + "</td></tr>"
                + "</table></td></tr></table></div>";
    }

    private static String escapeHtml(String raw) {
        return raw
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
