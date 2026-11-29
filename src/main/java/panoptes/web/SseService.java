package panoptes.web;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * A robust Server-Sent Events (SSE) manager for real-time frontend communication.
 * <p>
 * Because deep research jobs can take several minutes (or even hours), the backend must constantly 
 * stream status updates to the user interface. This service handles thread-safe SSE emitters and 
 * caches the entire event history for each job. If a user refreshes the page or loses connection, 
 * the cached history is instantly replayed upon reconnection, ensuring no updates are lost.
 * </p>
 */
@Service
public class SseService {
    // Behalte fertige Job-Logs noch 15 Minuten für evtl. Browser-Reloads im RAM
    private static final long COMPLETED_RETENTION_MS = TimeUnit.MINUTES.toMillis(15);
    // Sicherheitsnetz für abgebrochene/verwaiste Jobs: nach 3 Stunden aufräumen
    private static final long ABANDONED_RETENTION_MS = TimeUnit.HOURS.toMillis(3);

    private final Map<String, List<SseEmitter>> emittersMap = new ConcurrentHashMap<>();
    private final Map<String, List<String>> eventCache = new ConcurrentHashMap<>();
    private final Map<String, Boolean> jobCompleted = new ConcurrentHashMap<>();
    
    // Zeitstempel für das automatische Memory-Cleanup
    private final Map<String, Long> jobCreatedAt = new ConcurrentHashMap<>();
    private final Map<String, Long> jobCompletedAt = new ConcurrentHashMap<>();

    public SseEmitter createEmitter(String jobId) {
        jobCreatedAt.putIfAbsent(jobId, System.currentTimeMillis());

        SseEmitter emitter = new SseEmitter(1000 * 60 * 15L); 
        emittersMap.computeIfAbsent(jobId, k -> new CopyOnWriteArrayList<>()).add(emitter);
        
        emitter.onCompletion(() -> removeEmitter(jobId, emitter));
        emitter.onTimeout(() -> removeEmitter(jobId, emitter));
        emitter.onError(e -> removeEmitter(jobId, emitter));
        
        // 1. Send complete history to the client
        List<String> history = eventCache.get(jobId);
        if (history != null) {
            for (String msg : history) {
                try {
                    synchronized (emitter) {
                        emitter.send(SseEmitter.event().name("update").data(msg));
                    }
                } catch (Exception e) { 
                    removeEmitter(jobId, emitter);
                }
            }
        }
        
        // 2. If the job was already finished, send the 'DONE' Event.
        if (Boolean.TRUE.equals(jobCompleted.get(jobId))) {
            try {
                synchronized (emitter) {
                    emitter.send(SseEmitter.event().name("complete").data("DONE"));
                    emitter.complete();
                }
            } catch (Exception e) { 
                removeEmitter(jobId, emitter);
            }
        }
        
        return emitter;
    }

    private void removeEmitter(String jobId, SseEmitter emitter) {
        List<SseEmitter> emitters = emittersMap.get(jobId);
        if (emitters != null) emitters.remove(emitter);
    }

    public void sendUpdate(String jobId, String message) {
        jobCreatedAt.putIfAbsent(jobId, System.currentTimeMillis());
        eventCache.computeIfAbsent(jobId, k -> new CopyOnWriteArrayList<>()).add(message);
        
        List<SseEmitter> emitters = emittersMap.get(jobId);
        if (emitters != null) {
            for (SseEmitter emitter : emitters) {
                try {
                    synchronized (emitter) {
                        emitter.send(SseEmitter.event().name("update").data(message));
                    }
                } catch (Exception e) {
                    removeEmitter(jobId, emitter);
                }
            }
        }
    }

    public void sendComplete(String jobId) {
        jobCompleted.put(jobId, true);
        jobCompletedAt.put(jobId, System.currentTimeMillis());
        
        List<SseEmitter> emitters = emittersMap.get(jobId);
        if (emitters != null) {
            for (SseEmitter emitter : emitters) {
                try {
                    synchronized (emitter) {
                        emitter.send(SseEmitter.event().name("complete").data("DONE"));
                        emitter.complete();
                    }
                } catch (Exception e) {
                    removeEmitter(jobId, emitter);
                }
            }
            emittersMap.remove(jobId);
        }
    }

    /**
     * Läuft automatisch alle 5 Minuten und entfernt alte Jobs aus dem RAM.
     */
    @Scheduled(fixedRate = 5, timeUnit = TimeUnit.MINUTES)
    public void cleanupExpiredJobEvents() {
        long now = System.currentTimeMillis();

        // 1. Abgeschlossene Jobs nach 15 Minuten aus dem Cache löschen
        jobCompletedAt.forEach((jobId, completedTime) -> {
            if (now - completedTime > COMPLETED_RETENTION_MS) {
                evictJob(jobId);
            }
        });

        // 2. Verwaiste Jobs nach 3 Stunden löschen
        jobCreatedAt.forEach((jobId, createdTime) -> {
            if (now - createdTime > ABANDONED_RETENTION_MS) {
                evictJob(jobId);
            }
        });
    }

    private void evictJob(String jobId) {
        eventCache.remove(jobId);
        jobCompleted.remove(jobId);
        emittersMap.remove(jobId);
        jobCompletedAt.remove(jobId);
        jobCreatedAt.remove(jobId);
    }
}