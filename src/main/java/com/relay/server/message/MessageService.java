package com.relay.server.message;

import com.relay.protocol.FrameCodec;
import com.relay.protocol.RelayMessage;
import com.relay.server.ServerProperties;
import com.relay.server.ServerProperties.Caller;
import com.relay.server.message.StoredMessage.Status;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

@Slf4j
@Service
@Profile("server")
@RequiredArgsConstructor
public class MessageService {

    private static final Pattern TARGET = Pattern.compile("[A-Za-z0-9_.-]{1,100}");

    private final MessageStore store;
    private final MessageDispatcher dispatcher;
    private final ServerProperties props;

    public record SendRequest(String target, String title, String text, String level, String idempotencyKey) {
    }

    public MessageStore.InsertResult enqueue(Caller caller, SendRequest req) {
        if (!caller.isMessages()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "caller is not allowed to send messages");
        }
        validate(req);

        long pending = store.count(Status.QUEUED, Status.INFLIGHT);
        if (pending >= props.getMessages().getMaxQueued()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "message queue is full (" + pending + " pending) — is the Mac agent offline?");
        }

        Instant now = Instant.now();
        RelayMessage msg = RelayMessage.builder()
                .id(UUID.randomUUID().toString())
                .caller(caller.getName())
                .target(req.target())
                .title(req.title())
                .text(req.text())
                .level(req.level() == null ? "info" : req.level())
                .createdAt(now)
                .build();
        StoredMessage stored = StoredMessage.builder()
                .id(msg.id())
                .caller(caller.getName())
                .idempotencyKey(req.idempotencyKey())
                .target(req.target())
                .payload(FrameCodec.JSON.writeValueAsString(msg))
                .status(Status.QUEUED)
                .createdAt(now.toEpochMilli())
                .nextAttemptAt(now.toEpochMilli())
                .build();

        MessageStore.InsertResult result = store.insertIfAbsent(stored);
        if (!result.duplicate()) {
            log.info("queued message id={} caller={} target={}", stored.id(), stored.caller(), stored.target());
            dispatcher.trigger();
        }
        return result;
    }

    public Optional<StoredMessage> find(Caller caller, String id) {
        return store.findById(id).filter(m -> m.caller().equals(caller.getName()));
    }

    private void validate(SendRequest req) {
        if (req.target() == null || !TARGET.matcher(req.target()).matches()) {
            throw badRequest("target is required and must match " + TARGET.pattern());
        }
        if (req.text() == null || req.text().isBlank()) {
            throw badRequest("text is required");
        }
        if (req.text().length() > props.getMessages().getMaxTextLength()) {
            throw badRequest("text longer than " + props.getMessages().getMaxTextLength() + " characters");
        }
        if (req.title() != null && req.title().length() > 500) {
            throw badRequest("title longer than 500 characters");
        }
        if (req.level() != null && req.level().length() > 20) {
            throw badRequest("level longer than 20 characters");
        }
        if (req.idempotencyKey() != null && req.idempotencyKey().length() > 200) {
            throw badRequest("idempotencyKey longer than 200 characters");
        }
    }

    private static ResponseStatusException badRequest(String m) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, m);
    }
}
