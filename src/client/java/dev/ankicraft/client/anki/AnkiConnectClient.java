package dev.ankicraft.client.anki;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.ankicraft.AnkiCraftMod;
import dev.ankicraft.client.anki.AnkiModels.AnkiCard;
import dev.ankicraft.client.anki.AnkiModels.AnkiDeck;
import dev.ankicraft.client.config.AnkiCraftConfig;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AnkiConnectClient {
    private static final Pattern FIELD_SOUND_PATTERN = Pattern.compile("(?i)\\[sound:([^\\]]+)\\]");
    private static final Gson GSON = new Gson();
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private final AnkiCraftConfig config;

    public AnkiConnectClient(AnkiCraftConfig config) {
        this.config = config;
    }

    public CompletableFuture<Boolean> testConnection() {
        return invoke("version", null)
                .thenApply(res -> res != null && !res.isJsonNull())
                .exceptionally(ex -> false);
    }

    public CompletableFuture<Boolean> syncAnkiWeb() {
        return invoke("sync", null, Duration.ofSeconds(15))
                .thenApply(res -> true)
                .exceptionally(ex -> {
                    AnkiCraftMod.LOGGER.debug("AnkiWeb sync via AnkiConnect skipped/failed: {}", ex.getMessage());
                    return false;
                });
    }

    public CompletableFuture<List<AnkiDeck>> fetchDecks() {
        return invoke("deckNamesAndIds", null).thenCompose(namesEl -> {
            if (namesEl == null || !namesEl.isJsonObject()) {
                return CompletableFuture.completedFuture(List.of());
            }
            JsonObject namesObj = namesEl.getAsJsonObject();
            JsonArray deckNames = new JsonArray();
            for (String name : namesObj.keySet()) {
                deckNames.add(name);
            }
            JsonObject statsParams = new JsonObject();
            statsParams.add("decks", deckNames);

            return invoke("getDeckStats", statsParams).thenApply(statsEl -> {
                List<AnkiDeck> result = new ArrayList<>();
                JsonObject statsObj = (statsEl != null && statsEl.isJsonObject()) ? statsEl.getAsJsonObject() : new JsonObject();

                for (Map.Entry<String, JsonElement> entry : namesObj.entrySet()) {
                    String name = entry.getKey();
                    long id = entry.getValue().getAsLong();
                    int newCount = 0;
                    int learnCount = 0;
                    int reviewCount = 0;

                    JsonElement statEl = statsObj.get(String.valueOf(id));
                    if (statEl != null && statEl.isJsonObject()) {
                        JsonObject s = statEl.getAsJsonObject();
                        newCount = getInt(s, "new_count", 0);
                        learnCount = getInt(s, "learn_count", 0);
                        reviewCount = getInt(s, "review_count", 0);
                    }
                    result.add(new AnkiDeck(id, name, newCount, learnCount, reviewCount));
                }
                result.sort(Comparator.comparing(d -> d.name.toLowerCase()));
                return result;
            });
        });
    }

    public record StudyQueue(AnkiDeck deck, List<AnkiCard> cards) {}

    public CompletableFuture<StudyQueue> fetchStudyQueue(List<AnkiDeck> studyDecks) {
        return fetchStudyQueue(studyDecks, false).exceptionallyCompose(error -> {
            Throwable cause = error instanceof CompletionException ? error.getCause() : error;
            if (cause instanceof SchedulerUnavailableException) {
                return fetchStudyQueue(studyDecks, true);
            }
            return CompletableFuture.failedFuture(cause);
        });
    }

    private CompletableFuture<StudyQueue> fetchStudyQueue(List<AnkiDeck> studyDecks, boolean legacy) {
        CompletableFuture<StudyQueue> queue = CompletableFuture.completedFuture(null);
        for (AnkiDeck deck : studyDecks) {
            queue = queue.thenCompose(found -> {
                if (found != null) {
                    return CompletableFuture.completedFuture(found);
                }
                CompletableFuture<JsonArray> ids = legacy ? readReviewerHead(deck) : readSchedulerQueue(deck);
                return ids.thenCompose(this::fetchCardsInOrder)
                        .thenApply(cards -> {
                            // A queue is only valid for the deck that was selected for it.
                            if (cards.stream().anyMatch(card -> !deck.contains(card.deckName))) {
                                throw new IllegalStateException("Anki returned cards from outside " + deck.name);
                            }
                            return cards.isEmpty() ? null : new StudyQueue(deck, cards);
                        });
            });
        }
        return queue;
    }

    private CompletableFuture<JsonArray> readSchedulerQueue(AnkiDeck deck) {
        JsonObject reference = new JsonObject();
        reference.addProperty("id", Long.toString(deck.id));
        JsonObject navigation = new JsonObject();
        navigation.addProperty("view", "deckOverview");
        navigation.add("deck", reference);

        JsonObject request = new JsonObject();
        request.addProperty("fetchLimit", 60);
        return invokeScheduler("application.navigate", navigation)
                .thenCompose(ignored -> invokeScheduler("scheduling.getQueue", request))
                .thenApply(result -> {
                    JsonArray ids = new JsonArray();
                    for (JsonElement entry : result.getAsJsonObject().getAsJsonArray("cards")) {
                        ids.add(entry.getAsJsonObject().get("cardId").getAsLong());
                    }
                    return ids;
                });
    }

    private CompletableFuture<JsonArray> readReviewerHead(AnkiDeck deck) {
        JsonObject params = new JsonObject();
        params.addProperty("name", deck.name);
        // Older AnkiConnect versions expose the scheduler's head through the desktop reviewer.
        return invoke("guiDeckReview", params).thenCompose(opened -> {
            if (opened == null || opened.isJsonNull() || !opened.getAsBoolean()) {
                return CompletableFuture.completedFuture(new JsonArray());
            }
            return invoke("guiReviewActive", null)
                    .thenCompose(active -> active.getAsBoolean()
                            ? invoke("guiCurrentCard", null)
                            : CompletableFuture.completedFuture(null))
                    .handle((card, error) -> invoke("guiDeckOverview", params).thenApply(ignored -> {
                        if (error != null) {
                            throw new CompletionException(error);
                        }
                        JsonArray ids = new JsonArray();
                        if (card != null && !card.isJsonNull()) {
                            ids.add(card.getAsJsonObject().get("cardId").getAsLong());
                        }
                        return ids;
                    })).thenCompose(result -> result);
        });
    }

    private CompletableFuture<List<AnkiCard>> fetchCardsInOrder(JsonArray ids) {
        if (ids.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }
        JsonObject params = new JsonObject();
        params.add("cards", ids);
        return invoke("cardsInfo", params).thenApply(info -> {
            Map<Long, AnkiCard> byId = new HashMap<>();
            for (JsonElement entry : info.getAsJsonArray()) {
                AnkiCard card = parseCardObject(entry.getAsJsonObject());
                if (card != null) {
                    byId.put(card.cardId, card);
                }
            }
            List<AnkiCard> ordered = new ArrayList<>();
            for (JsonElement id : ids) {
                AnkiCard card = byId.get(id.getAsLong());
                if (card == null) {
                    throw new IllegalStateException("Anki's queue changed while loading cards");
                }
                ordered.add(card);
            }
            return ordered;
        });
    }

    private static class SchedulerUnavailableException extends RuntimeException {
        private SchedulerUnavailableException(String message) {
            super(message);
        }
    }

    private static AnkiCard parseCardObject(JsonObject obj) {
        long cardId = obj.has("cardId") ? obj.get("cardId").getAsLong() : 0L;
        if (cardId == 0L) {
            return null;
        }
        long noteId = obj.has("note") ? obj.get("note").getAsLong() : 0L;
        long deckId = obj.has("deckId") ? obj.get("deckId").getAsLong() : 0L;
        int cardType = getInt(obj, "type", 2);
        String deckName = obj.has("deckName") ? obj.get("deckName").getAsString() : "Default";
        String qHtml = obj.has("question") ? obj.get("question").getAsString() : "";
        String aHtml = obj.has("answer") ? obj.get("answer").getAsString() : "";

        List<String> nextReviews = new ArrayList<>();
        if (obj.has("nextReviews") && obj.get("nextReviews").isJsonArray()) {
            for (JsonElement nr : obj.getAsJsonArray("nextReviews")) {
                nextReviews.add(nr.getAsString());
            }
        }
        List<String> soundFiles = extractSoundFiles(obj);
        return new AnkiCard(cardId, noteId, deckId, cardType, deckName, qHtml, aHtml, nextReviews, soundFiles);
    }

    public CompletableFuture<Boolean> answerCard(long cardId, int ease) {
        JsonObject answerObj = new JsonObject();
        answerObj.addProperty("cardId", cardId);
        answerObj.addProperty("ease", ease);

        JsonArray answers = new JsonArray();
        answers.add(answerObj);

        JsonObject params = new JsonObject();
        params.add("answers", answers);

        return invoke("answerCards", params).thenApply(res -> {
            if (res != null && res.isJsonArray() && !res.getAsJsonArray().isEmpty()) {
                return res.getAsJsonArray().get(0).getAsBoolean();
            }
            return false;
        }).exceptionally(ex -> {
            AnkiCraftMod.LOGGER.warn("Failed to submit answer for card {}", cardId, ex);
            return false;
        });
    }

    public CompletableFuture<byte[]> retrieveMediaFile(String filename) {
        JsonObject params = new JsonObject();
        params.addProperty("filename", filename);
        return invoke("retrieveMediaFile", params).thenApply(res -> {
            if (res == null || res.isJsonNull() || !res.isJsonPrimitive()) {
                return null;
            }
            String b64 = res.getAsString();
            if (b64.isEmpty()) return null;
            return Base64.getDecoder().decode(b64);
        }).exceptionally(ex -> null);
    }

    private CompletableFuture<JsonElement> invoke(String action, JsonObject params) {
        return invoke(action, params, Duration.ofSeconds(5));
    }

    private CompletableFuture<JsonElement> invoke(String action, JsonObject params, Duration timeout) {
        JsonObject body = new JsonObject();
        body.addProperty("action", action);
        body.addProperty("version", 6);
        if (config.ankiConnectApiKey != null && !config.ankiConnectApiKey.isBlank()) {
            body.addProperty("key", config.ankiConnectApiKey.trim());
        }
        if (params != null) {
            body.add("params", params);
        }
        return send(URI.create(config.ankiConnectUrl), body, timeout, false);
    }

    private CompletableFuture<JsonElement> invokeScheduler(String method, JsonObject params) {
        JsonObject body = new JsonObject();
        body.addProperty("jsonrpc", "2.0");
        body.addProperty("id", 1);
        body.addProperty("method", method);
        body.add("params", params);
        return send(URI.create(config.ankiConnectUrl).resolve("/api/v1"), body, Duration.ofSeconds(5), true);
    }

    private CompletableFuture<JsonElement> send(URI uri, JsonObject body, Duration timeout, boolean schedulerApi) {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
        if (schedulerApi && config.ankiConnectApiKey != null && !config.ankiConnectApiKey.isBlank()) {
            request.header("Authorization", "Bearer " + config.ankiConnectApiKey.trim());
        }

        return http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString())
                .thenApply(resp -> {
                    if (schedulerApi && (resp.statusCode() == 404 || resp.statusCode() == 405)) {
                        throw new SchedulerUnavailableException("AnkiConnect /api/v1 is unavailable");
                    }
                    if (resp.statusCode() != 200) {
                        throw new RuntimeException("AnkiConnect HTTP " + resp.statusCode());
                    }
                    JsonElement payload = JsonParser.parseString(resp.body());
                    if (schedulerApi && (!payload.isJsonObject() || !payload.getAsJsonObject().has("jsonrpc"))) {
                        throw new SchedulerUnavailableException("AnkiConnect returned a legacy response");
                    }
                    JsonObject json = payload.getAsJsonObject();
                    JsonElement error = json.get("error");
                    if (error != null && !error.isJsonNull()) {
                        if (schedulerApi && error.isJsonObject()) {
                            JsonObject rpcError = error.getAsJsonObject();
                            if (getInt(rpcError, "code", 0) == -32601
                                    || (rpcError.get("data") instanceof JsonObject data
                                    && data.get("type") instanceof JsonPrimitive type
                                    && "unsupportedCapability".equals(type.getAsString()))) {
                                throw new SchedulerUnavailableException("AnkiConnect scheduler method is unavailable");
                            }
                        }
                        String message = error.isJsonObject()
                                ? error.getAsJsonObject().get("message").getAsString()
                                : error.getAsString();
                        throw new RuntimeException("AnkiConnect error: " + message);
                    }
                    return json.get("result");
                });
    }

    private static List<String> extractSoundFiles(JsonObject cardObj) {
        List<String> sounds = new ArrayList<>();
        if (!cardObj.has("fields") || !cardObj.get("fields").isJsonObject()) {
            return sounds;
        }
        JsonObject fieldsObj = cardObj.getAsJsonObject("fields");
        List<JsonObject> ordered = new ArrayList<>();
        for (Map.Entry<String, JsonElement> e : fieldsObj.entrySet()) {
            if (e.getValue().isJsonObject()) {
                ordered.add(e.getValue().getAsJsonObject());
            }
        }
        ordered.sort(Comparator.comparingInt(f -> getInt(f, "order", 0)));
        for (JsonObject field : ordered) {
            if (!field.has("value") || !field.get("value").isJsonPrimitive()) continue;
            Matcher m = FIELD_SOUND_PATTERN.matcher(field.get("value").getAsString());
            while (m.find()) {
                String name = m.group(1).trim();
                if (!name.isEmpty() && !sounds.contains(name)) {
                    sounds.add(name);
                }
            }
        }
        return sounds;
    }

    private static int getInt(JsonObject obj, String key, int fallback) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsInt() : fallback;
    }
}
