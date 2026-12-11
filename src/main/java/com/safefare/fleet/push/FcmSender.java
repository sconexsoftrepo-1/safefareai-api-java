package com.safefare.fleet.push;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.ApnsConfig;
import com.google.firebase.messaging.Aps;
import com.google.firebase.messaging.BatchResponse;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.MulticastMessage;
import com.google.firebase.messaging.Notification;
import com.google.firebase.messaging.SendResponse;
import com.safefare.fleet.push.PushTokenRepository.Target;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.FileInputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Sends FCM multicast messages through the Firebase Admin SDK (HTTP v1 API). Android tokens get data-only messages
 * with HIGH priority, so the app draws its own styled notification in every state; iOS tokens get the same data plus
 * a notification block, since iOS does not reliably wake a closed app for data-only messages.
 *
 * <p>Without credentials (local development) the sender is disabled and logs one warning at startup; the
 * application still starts. Errors never propagate to the caller.
 */
@Component
public class FcmSender {

    private static final Logger log = LoggerFactory.getLogger(FcmSender.class);
    private static final String APP_NAME = "safefare-push";
    /** FCM accepts at most 500 tokens per multicast. */
    private static final int MAX_TOKENS = 500;

    private final PushTokenRepository tokens;
    private final PushProperties props;
    private final FirebaseApp app;
    private final FirebaseMessaging messaging;

    public FcmSender(PushTokenRepository tokens, PushProperties props) {
        this.tokens = tokens;
        this.props = props;
        this.app = props.enabled() ? initialize(props.credentialsPath()) : null;
        this.messaging = app == null ? null : FirebaseMessaging.getInstance(app);
        if (!props.enabled()) {
            log.info("Push notifications are disabled (fleet.push.enabled=false)");
        }
    }

    private static FirebaseApp initialize(String credentialsPath) {
        String path = credentialsPath == null || credentialsPath.isBlank()
                ? System.getenv("GOOGLE_APPLICATION_CREDENTIALS") : credentialsPath.trim();
        if (path == null || path.isBlank()) {
            log.warn("Push notifications are off: no Firebase credentials (set FIREBASE_CREDENTIALS_PATH)");
            return null;
        }
        try (InputStream in = new FileInputStream(path)) {
            FirebaseOptions options = FirebaseOptions.builder().setCredentials(GoogleCredentials.fromStream(in)).build();
            FirebaseApp existing = FirebaseApp.getApps().stream().filter(a -> APP_NAME.equals(a.getName()))
                    .findFirst().orElse(null);
            FirebaseApp app = existing != null ? existing : FirebaseApp.initializeApp(options, APP_NAME);
            log.info("Push notifications are on (Firebase project {})", app.getOptions().getProjectId());
            return app;
        } catch (Exception e) {
            log.warn("Push notifications are off: Firebase credentials could not be loaded from {}: {}", path, e.toString());
            return null;
        }
    }

    @PreDestroy
    void close() {
        if (app != null) {
            app.delete();
        }
    }

    public boolean isEnabled() {
        return messaging != null;
    }

    /**
     * Sends {@code data} to every target: Android (and web) tokens data-only, iOS tokens with
     * {@code iosTitle} / {@code iosBody} as a visible notification. Invalid tokens are deleted.
     *
     * @param label        for the log, e.g. "Alert 1234"
     * @param severityName CRITICAL, MODERATE, GENERAL, NOTICE or null: APNs thread id and interruption level
     */
    public void send(String label, List<Target> targets, Map<String, String> data, String iosTitle, String iosBody,
                     String severityName) {
        if (messaging == null || targets.isEmpty()) {
            return;
        }
        List<Target> ios = new ArrayList<>();
        List<Target> other = new ArrayList<>();
        for (Target t : targets) {
            ("IOS".equals(t.platform()) ? ios : other).add(t);
        }
        AndroidConfig android = AndroidConfig.builder().setPriority(AndroidConfig.Priority.HIGH)
                .setTtl(props.ttl().toMillis()).build();
        for (List<Target> batch : partition(other)) {
            sendBatch(label, batch, MulticastMessage.builder().putAllData(data).setAndroidConfig(android));
        }
        if (!ios.isEmpty()) {
            String sev = severityName == null ? "other" : severityName.toLowerCase();
            ApnsConfig apns = ApnsConfig.builder()
                    .putHeader("apns-priority", "10")
                    .putHeader("apns-expiration", String.valueOf(Instant.now().plus(props.ttl()).getEpochSecond()))
                    .setAps(Aps.builder().setSound("default").setThreadId("safefare." + sev)
                            .putCustomData("interruption-level", "critical".equals(sev) ? "time-sensitive" : "active")
                            .build())
                    .build();
            Notification notification = Notification.builder().setTitle(iosTitle).setBody(iosBody).build();
            for (List<Target> batch : partition(ios)) {
                sendBatch(label, batch, MulticastMessage.builder().putAllData(data).setNotification(notification)
                        .setApnsConfig(apns));
            }
        }
    }

    private void sendBatch(String label, List<Target> batch, MulticastMessage.Builder message) {
        message.addAllTokens(batch.stream().map(Target::token).toList());
        try {
            BatchResponse res = messaging.sendEachForMulticast(message.build());
            log.info("{} push: {} sent, {} failed", label, res.getSuccessCount(), res.getFailureCount());
            if (res.getFailureCount() > 0) {
                cleanup(label, batch, res.getResponses());
            }
        } catch (FirebaseMessagingException e) {
            log.warn("{} push to {} tokens failed: {} {}", label, batch.size(), e.getMessagingErrorCode(), e.getMessage());
        } catch (RuntimeException e) {
            log.warn("{} push to {} tokens failed", label, batch.size(), e);
        }
    }

    /** Deletes tokens that FCM will never accept again; logs the other failures. */
    private void cleanup(String label, List<Target> batch, List<SendResponse> responses) {
        List<Long> invalid = new ArrayList<>();
        for (int i = 0; i < responses.size() && i < batch.size(); i++) {
            SendResponse r = responses.get(i);
            if (r.isSuccessful()) {
                continue;
            }
            FirebaseMessagingException e = r.getException();
            MessagingErrorCode code = e == null ? null : e.getMessagingErrorCode();
            Target t = batch.get(i);
            if (code == MessagingErrorCode.UNREGISTERED || code == MessagingErrorCode.SENDER_ID_MISMATCH
                    || (code == MessagingErrorCode.INVALID_ARGUMENT && isTokenError(e))) {
                invalid.add(t.id());
            } else if (code == MessagingErrorCode.THIRD_PARTY_AUTH_ERROR) {
                log.error("{} push: APNs rejected the request (check the APNs key in Firebase): token {}",
                        label, mask(t.token()));
            } else {
                log.warn("{} push failed for token {}: {} {}", label, mask(t.token()), code,
                        e == null ? null : e.getMessage());
            }
        }
        if (!invalid.isEmpty()) {
            try {
                tokens.deleteByIds(invalid);
                log.info("{} push: removed {} invalid tokens", label, invalid.size());
            } catch (RuntimeException e) {
                log.warn("{} push: invalid tokens could not be removed", label, e);
            }
        }
    }

    /** INVALID_ARGUMENT is also used for a bad payload; only a bad token means the token must go. */
    private static boolean isTokenError(FirebaseMessagingException e) {
        String m = e.getMessage();
        return m != null && m.toLowerCase().contains("registration token");
    }

    private static List<List<Target>> partition(List<Target> list) {
        List<List<Target>> parts = new ArrayList<>();
        for (int i = 0; i < list.size(); i += MAX_TOKENS) {
            parts.add(list.subList(i, Math.min(list.size(), i + MAX_TOKENS)));
        }
        return parts;
    }

    /** Last characters only: full tokens are never logged. */
    static String mask(String token) {
        return token == null || token.length() <= 8 ? "…" : "…" + token.substring(token.length() - 8);
    }
}
