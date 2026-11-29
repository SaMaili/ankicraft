package dev.ankicraft.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.ankicraft.AnkiCraftMod;
import dev.ankicraft.client.anki.AnkiConnectClient;
import dev.ankicraft.client.anki.AnkiConnectClient.StudyQueue;
import dev.ankicraft.client.anki.AnkiModels.AnkiCard;
import dev.ankicraft.client.anki.AnkiModels.AnkiDeck;
import dev.ankicraft.client.anki.AnkiModels.PendingReview;
import dev.ankicraft.client.anki.AnkiModels.StudyType;
import dev.ankicraft.client.anki.CardCache;
import dev.ankicraft.client.anki.SleepCardsClient;
import dev.ankicraft.client.config.AnkiCraftConfig;
import dev.ankicraft.client.render.AudioPlayer;
import dev.ankicraft.client.render.CardContentRenderer;
import dev.ankicraft.client.render.LatexRenderer;
import dev.ankicraft.client.ui.QuizScreen;
import dev.ankicraft.network.AnkiCraftNetwork.QuizResultPayload;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.entity.player.ChatVisiblity;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AnkiManager {
    private static final Pattern PROGRESS_PATTERN = Pattern.compile("(\\d+)\\s*/\\s*(\\d+)");
    private static AnkiManager instance;

    private final AnkiCraftConfig config;
    private final AnkiConnectClient ankiClient;
    private final SleepCardsClient sleepCardsClient;
    private final CardCache cache;
    private final LatexRenderer latexRenderer;
    private final CardContentRenderer contentRenderer;
    private final AudioPlayer audioPlayer;

    private final Deque<AnkiCard> cardQueue = new ArrayDeque<>();
    private volatile List<AnkiDeck> decks = List.of();
    private volatile List<String> selectedDecks;
    private volatile CompletableFuture<Boolean> syncOperation = CompletableFuture.completedFuture(false);

    private volatile boolean ankiConnected = false;
    private boolean serverSupportsAnkiCraft = false;

    private int streak = 0;
    private int reviewedToday = 0;
    private volatile long sleepCardsChallengeUntilMs = 0L;
    private volatile boolean pendingChallengeFocus = false;
    private volatile boolean learningActive = false;
    private volatile AnkiDeck currentStudyDeck = null;
    private volatile String lastSleepCardsMessage = "";
    private volatile long lastSleepCardsMessageUntilMs = 0L;

    public AnkiManager() {
        this.config = AnkiCraftConfig.load();
        this.selectedDecks = List.copyOf(config.selectedDecks);
        this.ankiClient = new AnkiConnectClient(config);
        this.sleepCardsClient = new SleepCardsClient(
                config,
                this::showSleepCardsMessage,
                this::handleSleepCardsCommands,
                this::handleSleepCardsReply
        );
        this.cache = CardCache.load();
        this.latexRenderer = new LatexRenderer();
        this.contentRenderer = new CardContentRenderer(latexRenderer, ankiClient);
        this.audioPlayer = new AudioPlayer(ankiClient);

        this.decks = List.copyOf(cache.decks);
        loadOfflineQueue();

        this.sleepCardsClient.start();
    }

    public static AnkiManager getInstance() {
        if (instance == null) {
            instance = new AnkiManager();
        }
        return instance;
    }

    public AnkiCraftConfig getConfig() {
        return config;
    }

    public SleepCardsClient getSleepCardsClient() {
        return sleepCardsClient;
    }

    public CardContentRenderer getContentRenderer() {
        return contentRenderer;
    }

    public AudioPlayer getAudioPlayer() {
        return audioPlayer;
    }

    public record DueSummary(int newCount, int learnCount, int reviewCount) {
        public int total() {
            return newCount + learnCount + reviewCount;
        }
    }

    public List<AnkiDeck> getDecks() {
        return decks;
    }

    public DueSummary getDueSummary() {
        List<AnkiDeck> activeDecks = getStudyDecks();
        int n = 0;
        int l = 0;
        int r = 0;
        for (AnkiDeck d : activeDecks) {
            n += Math.max(0, d.newCount);
            l += Math.max(0, d.learnCount);
            r += Math.max(0, d.reviewCount);
        }
        return new DueSummary(n, l, r);
    }

    public boolean isAnkiConnected() {
        return ankiConnected;
    }

    public boolean isSyncing() {
        return !syncOperation.isDone();
    }

    public boolean isServerSupportsAnkiCraft() {
        return serverSupportsAnkiCraft;
    }

    public void setServerSupportsAnkiCraft(boolean supported) {
        this.serverSupportsAnkiCraft = supported;
    }

    public int getStreak() {
        return streak;
    }

    public int getReviewedToday() {
        return reviewedToday;
    }

    public int getQueuedCount() {
        synchronized (cardQueue) {
            return cardQueue.size();
        }
    }

    public int getPendingReviewCount() {
        synchronized (cache) {
            return cache.pendingReviews.size();
        }
    }

    public CompletableFuture<Boolean> syncNow() {
        return refreshCards(config.autoSyncAnkiWeb);
    }

    public CompletableFuture<Boolean> refreshCards() {
        return refreshCards(false);
    }

    private synchronized CompletableFuture<Boolean> refreshCards(boolean syncAnkiWeb) {
        List<String> selection = selectedDecks;
        // Serialize deck navigation, queue reads and answers against the same Anki collection.
        syncOperation = syncOperation.thenCompose(ignored -> ankiClient.testConnection())
                .thenCompose(connected -> {
                    ankiConnected = connected;
                    if (!connected) {
                        loadOfflineQueue();
                        return CompletableFuture.completedFuture(false);
                    }
                    synchronized (cardQueue) {
                        cardQueue.clear();
                    }
                    return flushPendingReviews()
                            .thenCompose(ignored -> syncAnkiWeb
                                    ? ankiClient.syncAnkiWeb().thenApply(ok -> (Void) null)
                                    : CompletableFuture.completedFuture(null))
                            .thenCompose(ignored -> ankiClient.fetchDecks())
                            .thenCompose(fetchedDecks -> {
                                List<AnkiDeck> studyDecks = getStudyDecks(fetchedDecks, selection);
                                AnkiDeck preferred = currentStudyDeck;
                                if (preferred != null) {
                                    studyDecks.sort(Comparator.comparing(deck -> deck.id != preferred.id));
                                }
                                return ankiClient.fetchStudyQueue(studyDecks)
                                        .thenApply(queue -> publishStudyQueue(selection, fetchedDecks, queue));
                            });
                }).exceptionally(error -> {
                    AnkiCraftMod.LOGGER.warn("Could not refresh Anki's review queue", error);
                    return false;
                });
        return syncOperation;
    }

    private boolean publishStudyQueue(List<String> selection, List<AnkiDeck> fetchedDecks, StudyQueue queue) {
        synchronized (cardQueue) {
            if (!selection.equals(selectedDecks)) {
                return false;
            }
            decks = List.copyOf(fetchedDecks);
            currentStudyDeck = queue == null ? null : queue.deck();
            List<AnkiCard> cards = queue == null ? List.of() : queue.cards();
            synchronized (cache) {
                // Do not advance past the scheduler head if Anki has yet to accept its answer.
                if (!cards.isEmpty() && cache.pendingReviews.stream()
                        .anyMatch(review -> review.cardId == cards.getFirst().cardId)) {
                    return false;
                }
                for (AnkiCard card : cards) {
                    if (card.deckId == 0L) {
                        card.deckId = resolveDeckId(card.deckName);
                    }
                }
                cardQueue.addAll(cards);
                cache.decks = new ArrayList<>(fetchedDecks);
                cache.cards = new ArrayList<>(cards);
                cache.schedulerOrdered = true;
                cache.lastSyncMs = System.currentTimeMillis();
                cache.save();
            }
            return true;
        }
    }

    private CompletableFuture<Void> flushPendingReviews() {
        List<PendingReview> toFlush;
        synchronized (cache) {
            if (cache.pendingReviews.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            toFlush = new ArrayList<>(cache.pendingReviews);
        }

        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        List<PendingReview> succeeded = new ArrayList<>();
        for (PendingReview pr : toFlush) {
            chain = chain.thenCompose(v -> ankiClient.answerCard(pr.cardId, pr.ease).thenAccept(ok -> {
                if (ok) succeeded.add(pr);
            }));
        }
        return chain.thenRun(() -> {
            if (!succeeded.isEmpty()) {
                synchronized (cache) {
                    cache.pendingReviews.removeAll(succeeded);
                    cache.save();
                }
            }
        });
    }

    public void onDeckSelectionChanged() {
        synchronized (cardQueue) {
            selectedDecks = List.copyOf(config.selectedDecks);
            currentStudyDeck = null;
            cardQueue.removeIf(card -> !matchesSelectedDecks(card.deckName));
        }
    }

    public boolean matchesSelectedDecks(String deckName) {
        List<String> selection = selectedDecks;
        if (selection.isEmpty()) {
            return true;
        }
        return selection.stream().anyMatch(name -> deckName != null
                && (deckName.equals(name) || deckName.startsWith(name + "::")));
    }

    public AnkiCard pollNextCard() {
        synchronized (cardQueue) {
            while (!cardQueue.isEmpty()) {
                AnkiCard next = cardQueue.removeFirst();
                if (matchesSelectedDecks(next.deckName) && (ankiConnected || offlineCardAllowed(next))) {
                    return next;
                }
            }
            return null;
        }
    }

    public void pushCardToFront(AnkiCard card) {
        if (card == null || !matchesSelectedDecks(card.deckName)) return;
        synchronized (cardQueue) {
            cardQueue.removeIf(queued -> queued.cardId == card.cardId);
            cardQueue.addFirst(card);
        }
    }

    public boolean undoLastReview(AnkiCard card, int previousStreak, int previousReviewedToday) {
        if (isSyncing()) {
            return false;
        }
        synchronized (cardQueue) {
            synchronized (cache) {
                int index = cache.pendingReviews.size() - 1;
                if (index < 0 || cache.pendingReviews.get(index).cardId != card.cardId) {
                    return false;
                }
                PendingReview review = cache.pendingReviews.remove(index);
                streak = Math.max(0, previousStreak);
                reviewedToday = Math.max(0, previousReviewedToday);
                cardQueue.removeIf(queued -> queued.cardId == card.cardId);
                cache.cards.removeIf(cached -> cached.cardId == card.cardId);
                cache.cards.addFirst(card);
                if (!ankiConnected) {
                    updateLocalDeckCounts(card, review.ease, -1);
                }
                cache.save();
                return true;
            }
        }
    }

    public enum RatingResult { CONFIRMED, QUEUED_OFFLINE, UNCONFIRMED }

    public synchronized CompletableFuture<RatingResult> submitAnswer(AnkiCard card, int ease) {
        Minecraft mc = Minecraft.getInstance();
        CompletableFuture<RatingResult> result = syncOperation.thenCompose(ignored -> {
            if (!ankiConnected) {
                return CompletableFuture.completedFuture(RatingResult.QUEUED_OFFLINE);
            }
            return ankiClient.answerCard(card.cardId, ease)
                    .thenApply(accepted -> accepted ? RatingResult.CONFIRMED : RatingResult.UNCONFIRMED);
        }).thenCompose(rating -> mc.submit(() -> {
            if (rating != RatingResult.UNCONFIRMED) {
                recordAnswer(card, ease, rating == RatingResult.QUEUED_OFFLINE);
            }
            return rating;
        }));
        syncOperation = result.handle((rating, error) -> error == null && rating == RatingResult.CONFIRMED);
        return result;
    }

    private void recordAnswer(AnkiCard card, int ease, boolean offline) {
        reviewedToday++;
        if (ease >= 3) {
            streak++;
        } else if (ease == 1) {
            streak = 0;
        }

        synchronized (cardQueue) {
            synchronized (cache) {
                cardQueue.removeIf(queued -> queued.cardId == card.cardId);
                cache.cards.removeIf(cached -> cached.cardId == card.cardId);
                if (offline) {
                    updateLocalDeckCounts(card, ease, 1);
                    if (ease == 1) {
                        // Preserve offline retries while leaving the answered card's type intact.
                        int learningType = card.cardType == 2 || card.cardType == 3 ? 3 : 1;
                        AnkiCard retry = new AnkiCard(card.cardId, card.noteId, card.deckId, learningType,
                                card.deckName, card.questionHtml, card.answerHtml, card.nextReviews, card.soundFiles);
                        cardQueue.addLast(retry);
                        cache.cards.add(retry);
                    }
                    cache.pendingReviews.add(new PendingReview(card.cardId, ease, System.currentTimeMillis()));
                }
                cache.save();
            }
        }

        // Report answer event to SleepCards private server
        long deckId = card.deckId != 0L ? card.deckId : resolveDeckId(card.deckName);
        sleepCardsClient.enqueueAnswer(card.cardId, card.noteId, deckId, ease, card.cardType);

        // Dispatch rewards / feedback
        Minecraft mc = Minecraft.getInstance();
        if (serverSupportsAnkiCraft && ClientPlayNetworking.canSend(QuizResultPayload.TYPE)) {
            ClientPlayNetworking.send(new QuizResultPayload(
                    ease,
                    streak,
                    config.rewardsEnabled,
                    config.penaltiesEnabled
            ));
        } else if (mc.player != null) {
            // Pure Vanilla server / client-only feedback
            if (ease >= 3) {
                mc.player.playSound(SoundEvents.EXPERIENCE_ORB_PICKUP, 0.45f, 1.2f);
                mc.player.sendOverlayMessage(
                        Component.literal("✓ AnkiCraft: Streak " + streak + "!")
                                .withStyle(ChatFormatting.GREEN)
                );
            } else if (ease == 1) {
                mc.player.sendOverlayMessage(
                        Component.literal("↻ Karte wiederholt (Streak zurückgesetzt)")
                                .withStyle(ChatFormatting.GOLD)
                );
            }
        }
    }

    private void loadOfflineQueue() {
        synchronized (cardQueue) {
            synchronized (cache) {
                cardQueue.clear();
                for (AnkiCard card : cache.cards) {
                    if (matchesSelectedDecks(card.deckName) && offlineCardAllowed(card)) {
                        cardQueue.addLast(card);
                    }
                }
            }
        }
    }

    private boolean offlineCardAllowed(AnkiCard card) {
        if (cache.schedulerOrdered) {
            return true;
        }
        // Older caches contain raw search results, so check their last known deck counts.
        boolean knownDeck = false;
        for (AnkiDeck deck : decks) {
            if (deck.name.equals(card.deckName)) {
                knownDeck = true;
            }
            if (deck.contains(card.deckName) && matchesSelectedDecks(deck.name)
                    && deck.remaining(card.studyType()) <= 0) {
                return false;
            }
        }
        return knownDeck;
    }

    private void updateLocalDeckCounts(AnkiCard card, int ease, int direction) {
        for (AnkiDeck deck : decks) {
            if (!deck.contains(card.deckName)) continue;
            switch (card.studyType()) {
                case NEW -> deck.newCount = Math.max(0, deck.newCount - direction);
                case REVIEW -> deck.reviewCount = Math.max(0, deck.reviewCount - direction);
                case LEARNING -> {
                    if (ease != 1) {
                        deck.learnCount = Math.max(0, deck.learnCount - direction);
                    }
                }
            }
            if (ease == 1 && card.studyType() != StudyType.LEARNING) {
                deck.learnCount = Math.max(0, deck.learnCount + direction);
            }
        }
    }

    private List<AnkiDeck> getStudyDecks() {
        return getStudyDecks(decks, selectedDecks);
    }

    private static List<AnkiDeck> getStudyDecks(List<AnkiDeck> decks, List<String> selection) {
        List<AnkiDeck> result = new ArrayList<>();
        for (AnkiDeck deck : decks) {
            if (selection.isEmpty() ? !deck.name.contains("::") : selection.contains(deck.name)
                    && selection.stream().noneMatch(parent -> deck.name.startsWith(parent + "::"))) {
                result.add(deck);
            }
        }
        return result;
    }

    private long resolveDeckId(String deckName) {
        if (deckName == null || deckName.isEmpty()) {
            return 0L;
        }
        for (AnkiDeck d : decks) {
            if (deckName.equals(d.name)) {
                return d.id;
            }
        }
        return 0L;
    }

    private void showSleepCardsMessage(String msg) {
        if (msg == null || msg.isBlank() || !config.sleepCardsShowMessages) {
            return;
        }
        this.lastSleepCardsMessage = msg;
        this.lastSleepCardsMessageUntilMs = System.currentTimeMillis() + 5000L;
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.sendOverlayMessage(
                        Component.literal("[SleepCards] " + msg).withStyle(ChatFormatting.AQUA)
                );
            }
        });
    }

    public String getActiveSleepCardsMessage() {
        if (!lastSleepCardsMessage.isEmpty() && System.currentTimeMillis() < lastSleepCardsMessageUntilMs) {
            return lastSleepCardsMessage;
        }
        return "";
    }

    private void handleSleepCardsCommands(JsonArray commands) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            for (JsonElement el : commands) {
                if (!el.isJsonObject()) {
                    continue;
                }
                JsonObject c = el.getAsJsonObject();
                String kind = c.has("type") && c.get("type").isJsonPrimitive()
                        ? c.get("type").getAsString()
                        : null;

                if ("focus".equals(kind)) {
                    sleepCardsChallengeUntilMs = System.currentTimeMillis() + 300_000L;
                    reportSleepCardsStatus();
                    boolean startReview = !c.has("start_review") || c.get("start_review").getAsBoolean();
                    if (startReview && mc.player != null && !(mc.gui.screen() instanceof QuizScreen)) {
                        if (mc.player.isDeadOrDying() || mc.gui.screen() instanceof DeathScreen) {
                            pendingChallengeFocus = true;
                        } else {
                            openServerChallengeQuiz(mc);
                        }
                    }
                } else if ("close".equals(kind) || "unfocus".equals(kind) || "done".equals(kind)) {
                    sleepCardsChallengeUntilMs = 0L;
                    pendingChallengeFocus = false;
                    if (mc.gui.screen() instanceof QuizScreen qs) {
                        qs.onClose();
                    }
                }

                if (c.has("text") && c.get("text").isJsonPrimitive()) {
                    showSleepCardsMessage(c.get("text").getAsString());
                }
            }
        });
    }

    public void flushAndSaveBeforeClose() {
        synchronized (cache) {
            cache.save();
        }
        config.save();
        sleepCardsClient.wakeWorker();
        if (ankiConnected) {
            syncNow();
        }
    }

    public boolean consumePendingChallengeFocus() {
        if (pendingChallengeFocus) {
            pendingChallengeFocus = false;
            return true;
        }
        return false;
    }

    public void openServerChallengeQuiz(Minecraft mc) {
        mc.gui.setScreen(new QuizScreen(true, null));
    }

    public boolean isSleepCardsChallengeActive() {
        return System.currentTimeMillis() < sleepCardsChallengeUntilMs;
    }

    public boolean isLearningActive() {
        return learningActive;
    }

    public void reportLearningState(boolean active) {
        if (this.learningActive == active) {
            return;
        }
        this.learningActive = active;
        if (!config.sleepCardsEnabled || config.sleepCardsToken == null || config.sleepCardsToken.isBlank()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null
                    && mc.player.connection != null
                    && !mc.player.isDeadOrDying()
                    && mc.options.chatVisibility().get() != ChatVisiblity.HIDDEN) {
                mc.player.connection.sendCommand(active ? "anki lernen" : "anki fertig");
            }
        });
    }

    public void resetLearningState() {
        this.learningActive = false;
        this.sleepCardsChallengeUntilMs = 0L;
        this.pendingChallengeFocus = false;
    }

    public void reportNoDueCards() {
        if (!config.sleepCardsEnabled || config.sleepCardsToken == null || config.sleepCardsToken.isBlank()) {
            return;
        }
        sleepCardsClient.enqueueStatus(0, resolveReportedDeckName());
    }

    private String resolveReportedDeckName() {
        String targetDeck = config.sleepCardsDeck != null ? config.sleepCardsDeck.trim() : "";
        if (!targetDeck.isEmpty()) {
            for (AnkiDeck d : decks) {
                if (d.name.equals(targetDeck) || d.name.startsWith(targetDeck + "::")) {
                    return d.name;
                }
            }
        }
        if (!config.selectedDecks.isEmpty()) {
            return config.selectedDecks.get(0);
        }
        if (!decks.isEmpty()) {
            return decks.get(0).name;
        }
        return targetDeck.isEmpty() ? "Default" : targetDeck;
    }

    private void reportSleepCardsStatus() {
        String targetDeck = config.sleepCardsDeck != null ? config.sleepCardsDeck.trim() : "";
        String reportedDeck = "";
        int due = 0;

        if (!targetDeck.isEmpty()) {
            for (AnkiDeck d : decks) {
                if (d.name.equals(targetDeck) || d.name.startsWith(targetDeck + "::")) {
                    due += d.totalDue();
                    if (reportedDeck.isEmpty()) {
                        reportedDeck = d.name;
                    }
                }
            }
        }

        if (reportedDeck.isEmpty()) {
            if (!config.selectedDecks.isEmpty()) {
                for (AnkiDeck d : decks) {
                    if (config.selectedDecks.contains(d.name)) {
                        due += d.totalDue();
                    }
                }
                reportedDeck = config.selectedDecks.get(0);
            } else if (!decks.isEmpty()) {
                for (AnkiDeck d : decks) {
                    due += d.totalDue();
                }
                reportedDeck = decks.get(0).name;
            } else {
                due = getQueuedCount();
                reportedDeck = targetDeck.isEmpty() ? "Default" : targetDeck;
            }
        }

        sleepCardsClient.enqueueStatus(due, reportedDeck);
    }

    private void handleSleepCardsReply(JsonObject reply) {
        if (System.currentTimeMillis() > sleepCardsChallengeUntilMs) {
            return;
        }
        Boolean finished = null;
        if (reply.has("done") && reply.get("done").isJsonPrimitive()) {
            finished = reply.get("done").getAsBoolean();
        } else if (reply.has("remaining") && reply.get("remaining").isJsonPrimitive()) {
            try {
                finished = reply.get("remaining").getAsInt() <= 0;
            } catch (Exception ignored) {
            }
        } else if (reply.has("message") && reply.get("message").isJsonPrimitive()) {
            Matcher m = PROGRESS_PATTERN.matcher(reply.get("message").getAsString());
            if (m.find()) {
                try {
                    int doneCount = Integer.parseInt(m.group(1));
                    int totalCount = Integer.parseInt(m.group(2));
                    if (totalCount > 0) {
                        finished = doneCount >= totalCount;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }

        if (finished == null) {
            return;
        }

        final boolean isDone = finished;
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (isDone) {
                sleepCardsChallengeUntilMs = 0L;
                pendingChallengeFocus = false;
                if (mc.gui.screen() instanceof QuizScreen qs) {
                    qs.onClose();
                }
            } else if (mc.player != null && !(mc.gui.screen() instanceof QuizScreen)) {
                if (mc.player.isDeadOrDying() || mc.gui.screen() instanceof DeathScreen) {
                    pendingChallengeFocus = true;
                } else {
                    openServerChallengeQuiz(mc);
                }
            }
        });
    }
}
