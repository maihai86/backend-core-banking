package com.cbpoc.rail;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.cbpoc.platform.auth.ServiceTokens;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

/**
 * The creditor account number chooses the behaviour:
 * <ul>
 *   <li>FAIL...: accepted, then a FAILED callback</li>
 *   <li>LATE...: pays out, but the response takes longer than any client waits, there is no callback, and the first
 *       two status queries still say PENDING</li>
 *   <li>LOST...: the first request disappears (503, and a query says 404); a resend works like the default</li>
 *   <li>TWICE...: like the default, but every callback is delivered twice</li>
 *   <li>anything else: accepted, then a SUCCESS callback</li>
 * </ul>
 */
@RestController
public class TransferController {

    public enum Status {
        PENDING, SUCCESS, FAILED
    }

    public record TransferRequest(UUID endToEndId, String creditorBank, String creditorAccountNo, long amount,
                                  String currency) {
    }

    public record Answer(Status status, String code) {
    }

    record Callback(UUID endToEndId, Status status, String code) {
    }

    private static final class Transfer {
        final TransferRequest request;
        final LocalDate receivedOn = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        Answer answer = new Answer(Status.PENDING, null);
        int pendingQueries;

        Transfer(TransferRequest request) {
            this.request = request;
        }
    }

    private static final Logger log = LoggerFactory.getLogger(TransferController.class);

    private final Map<UUID, Transfer> transfers = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> dropped = new ConcurrentHashMap<>();
    private final RestClient payment;
    private final long slowResponseMillis;

    public TransferController(RestClient.Builder builder, @Value("${cbpoc.payment.base-url}") String paymentUrl,
                              @Value("${cbpoc.auth.token-uri}") String tokenUri,
                              @Value("${cbpoc.auth.client-id}") String clientId,
                              @Value("${cbpoc.auth.client-secret}") String secret,
                              @Value("${cbpoc.rail.slow-response-ms:8000}") long slowResponseMillis) {
        this.payment = builder.baseUrl(paymentUrl)
                .requestInterceptor(ServiceTokens.clientCredentials(tokenUri, clientId, secret)).build();
        this.slowResponseMillis = slowResponseMillis;
    }

    @PostMapping("/transfers")
    public ResponseEntity<Answer> accept(@RequestBody TransferRequest request) throws InterruptedException {
        String account = request.creditorAccountNo();
        if (account.startsWith("LOST") && dropped.putIfAbsent(request.endToEndId(), true) == null) {
            return ResponseEntity.status(503).build();
        }
        var created = new Transfer(request);
        Transfer transfer = transfers.putIfAbsent(request.endToEndId(), created);
        if (transfer != null) { // a resend: same id, same transfer, never a second payout
            return ResponseEntity.ok(answerOf(transfer));
        }
        if (account.startsWith("LATE")) {
            synchronized (created) {
                created.answer = new Answer(Status.SUCCESS, "00");
                created.pendingQueries = 2;
            }
            Thread.sleep(slowResponseMillis);
            return ResponseEntity.ok(new Answer(Status.PENDING, null));
        }
        Thread.startVirtualThread(() -> finish(created));
        return ResponseEntity.ok(new Answer(Status.PENDING, null));
    }

    @GetMapping("/transfers/{id}")
    public ResponseEntity<Answer> query(@PathVariable UUID id) {
        Transfer transfer = transfers.get(id);
        return transfer == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(answerOf(transfer));
    }

    public record StatementLine(String ref, String direction, long amount, String currency, LocalDate valueDate) {
    }

    /** What the rail really paid out, whether or not anybody was told: the independent side of reconciliation. */
    @GetMapping("/statement-lines")
    public List<StatementLine> statement() {
        return transfers.values().stream().filter(t -> {
            synchronized (t) {
                return t.answer.status() == Status.SUCCESS;
            }
        }).map(t -> new StatementLine(t.request.endToEndId().toString(), "OUT", t.request.amount(),
                t.request.currency(), t.receivedOn)).toList();
    }

    private static Answer answerOf(Transfer transfer) {
        synchronized (transfer) {
            if (transfer.pendingQueries > 0) {
                transfer.pendingQueries--;
                return new Answer(Status.PENDING, null);
            }
            return transfer.answer;
        }
    }

    private void finish(Transfer transfer) {
        String account = transfer.request.creditorAccountNo();
        var answer = account.startsWith("FAIL") ? new Answer(Status.FAILED, "ACCOUNT_CLOSED")
                : new Answer(Status.SUCCESS, "00");
        pause(300);
        synchronized (transfer) {
            transfer.answer = answer;
        }
        deliver(new Callback(transfer.request.endToEndId(), answer.status(), answer.code()));
        if (account.startsWith("TWICE")) {
            deliver(new Callback(transfer.request.endToEndId(), answer.status(), answer.code()));
        }
    }

    private void deliver(Callback callback) {
        for (int attempt = 1; attempt <= 5; attempt++) {
            try {
                payment.post().uri("/rail/callbacks").contentType(MediaType.APPLICATION_JSON).body(callback).retrieve()
                        .toBodilessEntity();
                return;
            } catch (RuntimeException e) {
                log.warn("callback {} attempt {} failed: {}", callback.endToEndId(), attempt, e.toString());
                pause(500L * attempt);
            }
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
