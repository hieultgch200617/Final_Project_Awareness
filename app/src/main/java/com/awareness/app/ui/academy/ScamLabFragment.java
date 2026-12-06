package com.awareness.app.ui.academy;

import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Bundle;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.ColorRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.navigation.Navigation;

import com.awareness.app.R;
import com.awareness.app.databinding.FragmentScamLabBinding;
import com.awareness.app.model.ScamScenario;
import com.awareness.app.utils.Constants;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.snackbar.Snackbar;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.QueryDocumentSnapshot;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Scam Lab, multiple-choice version.
 *
 * The player reads a fake scam message (plain text, nothing to tap) and answers one question per
 * red flag: "Which part of the message is a red flag?" with four choices. The rules live in
 * ScamLabEngine: 2 wrong answers end the game, one hint removes two wrong choices.
 *
 * The scenarios in Firestore (collection "scam_scenarios") did not change, so the admin CMS and
 * every scenario already saved there keep working.
 */
public class ScamLabFragment extends Fragment {

    private FragmentScamLabBinding binding;
    private FirebaseFirestore db;
    private String currentUserId;

    private ScamLabEngine engine;

    // The message as text we can paint highlights on (found / revealed red flags)
    private SpannableString spannableMessage;

    // The four answer buttons (btnOption0..3), same pattern as the Daily Quiz
    private MaterialButton[] optionButtons;

    // answered: the current question has been answered. submitted: the score was already saved.
    private boolean answered  = false;
    private boolean submitted = false;

    // ── Lifecycle ─────────────────────────────────────────────────

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater,
                             @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = FragmentScamLabBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        db            = FirebaseFirestore.getInstance();
        currentUserId = FirebaseAuth.getInstance().getCurrentUser().getUid();

        binding.toolbar.setNavigationOnClickListener(v ->
                Navigation.findNavController(v).navigateUp());

        optionButtons = new MaterialButton[]{
                binding.btnOption0, binding.btnOption1, binding.btnOption2, binding.btnOption3};
        for (int i = 0; i < optionButtons.length; i++) {
            final int choice = i;
            optionButtons[i].setOnClickListener(v -> onAnswer(choice));
        }

        binding.btnHint.setOnClickListener(v -> onHint());
        binding.btnNext.setOnClickListener(v -> onNext());

        // Result screen buttons
        binding.btnPlayAgain.setOnClickListener(v -> loadRandomScenario());
        binding.btnBackToAcademy.setOnClickListener(v ->
                Navigation.findNavController(requireView()).navigateUp());

        loadRandomScenario();
    }

    // ── Data Loading ──────────────────────────────────────────────

    /**
     * Fetches all published scenarios from Firestore,
     * then picks one at random to display.
     *
     * We load all (max ~20 scenarios) because Firestore doesn't
     * support random document selection natively. With a small
     * collection this is fine and cheap.
     */
    private void loadRandomScenario() {
        showState(GameState.LOADING);

        db.collection("scam_scenarios")
                .whereEqualTo("published", true)
                .get()
                .addOnSuccessListener(querySnapshot -> {
                    if (binding == null) return;   // the player left the screen while loading

                    List<ScamScenario> scenarios = new ArrayList<>();
                    for (QueryDocumentSnapshot doc : querySnapshot) {
                        ScamScenario s = doc.toObject(ScamScenario.class);
                        scenarios.add(s);
                    }

                    if (scenarios.isEmpty()) {
                        // No scenarios in Firestore yet — load the hardcoded demo
                        startGame(buildDemoScenario());
                    } else {
                        // Pick a random scenario
                        ScamScenario picked = scenarios.get(
                                new Random().nextInt(scenarios.size()));
                        startGame(picked);
                    }
                })
                .addOnFailureListener(e -> {
                    if (binding == null) return;
                    // Network error — fall back to demo scenario
                    startGame(buildDemoScenario());
                });
    }

    // ── Game Start ────────────────────────────────────────────────

    /**
     * Builds the game engine for a scenario and shows the first question.
     */
    private void startGame(ScamScenario scenario) {
        ScamLabEngine newEngine = new ScamLabEngine(scenario);
        if (newEngine.getTotalFlags() == 0) {
            // A scenario whose red flags can't be found in its message can't be played: use the demo
            newEngine = new ScamLabEngine(buildDemoScenario());
        }
        engine    = newEngine;
        submitted = false;

        ScamScenario playing = engine.getScenario();
        renderScenarioHeader(playing);
        renderMessage(playing);
        showQuestion();

        showState(GameState.PLAYING);
    }

    /**
     * Fills in the sender header (avatar letter, name, type badge).
     */
    private void renderScenarioHeader(ScamScenario scenario) {
        String sender = scenario.getSenderLabel() != null && !scenario.getSenderLabel().isEmpty()
                ? scenario.getSenderLabel() : "Unknown";

        // First letter of sender for the avatar circle
        binding.tvSenderAvatar.setText(sender.substring(0, 1).toUpperCase());
        binding.tvSenderName.setText(sender);
        binding.tvScenarioCategory.setText(scenario.getCategory());

        // Format the type label nicely
        String typeLabel;
        switch (scenario.getScenarioType() != null ? scenario.getScenarioType() : "") {
            case "email":   typeLabel = "📧 Email"; break;
            case "webpage": typeLabel = "🌐 Webpage"; break;
            default:        typeLabel = "📱 SMS Message";
        }
        binding.tvScenarioType.setText(typeLabel);
    }

    /**
     * Shows the scam message as plain, read-only text. Red-flag words are NOT marked, because that
     * would give the answers away. Flags the player finds (or that get revealed after a wrong
     * answer) are painted later by highlightFlag().
     */
    private void renderMessage(ScamScenario scenario) {
        String message = scenario.getMessage() != null ? scenario.getMessage() : "";
        spannableMessage = new SpannableString(message);
        binding.tvMessage.setText(spannableMessage);
    }

    // ── Questions ─────────────────────────────────────────────────

    /** Puts the engine's current question on screen with fresh, clickable answer buttons. */
    private void showQuestion() {
        ScamLabEngine.Question q = engine.getCurrentQuestion();
        answered = false;

        binding.tvQuestionLabel.setText(
                "Question " + engine.getQuestionNumber() + " of " + engine.getTotalFlags());
        binding.tvQuestion.setText(q.prompt);

        for (int i = 0; i < optionButtons.length; i++) {
            MaterialButton button = optionButtons[i];
            if (i < q.options.size()) {
                button.setVisibility(View.VISIBLE);
                button.setText(q.options.get(i));
                button.setEnabled(true);
                button.setAlpha(1f);
                styleOption(button, R.color.surface_variant, R.color.text_primary);
            } else {
                button.setVisibility(View.GONE);
            }
        }

        binding.cardExplanation.setVisibility(View.GONE);
        binding.btnNext.setVisibility(View.GONE);

        setHintEnabled(engine.canUseHint());
        updateFlagCounter();
        updateLives();

        // Back to the top so the player reads the message first
        binding.scrollView.post(() -> {
            if (binding != null) binding.scrollView.smoothScrollTo(0, 0);
        });
    }

    /**
     * The player tapped one of the four choices. Colours the buttons, reveals where the red flag
     * was in the message, and shows why it is a red flag. A wrong answer costs a life.
     */
    private void onAnswer(int chosen) {
        if (binding == null || answered) return;
        answered = true;

        ScamLabEngine.Question q = engine.getCurrentQuestion();
        boolean correct = engine.submitAnswer(chosen);

        // Right answer turns green; a wrong choice turns red
        styleOption(optionButtons[q.correctIndex], R.color.guardian_green, R.color.white);
        if (!correct) styleOption(optionButtons[chosen], R.color.error_red, R.color.white);

        // Show where it is in the message: solid red if found, amber if the player missed it
        highlightFlag(q.flag, correct);

        String name = q.flag.getLabel() != null && !q.flag.getLabel().isEmpty()
                ? q.flag.getLabel() : "Red flag";
        String why  = q.flag.getExplanation() != null ? q.flag.getExplanation() : "";

        if (correct) {
            binding.tvResultLabel.setText("✅ Correct: " + name);
            binding.tvExplanation.setText(why);
        } else {
            int lives = engine.getLivesLeft();
            String livesText = lives == 0 ? "Game over!"
                    : lives + (lives == 1 ? " life left." : " lives left.");
            binding.tvResultLabel.setText("❌ Not quite. " + livesText);
            binding.tvExplanation.setText(
                    "The red flag was “" + q.getCorrectText() + "” (" + name + ").\n\n" + why);
        }
        binding.tvResultLabel.setTextColor(ContextCompat.getColor(requireContext(),
                correct ? R.color.guardian_green : R.color.error_red));
        binding.cardExplanation.setVisibility(View.VISIBLE);

        binding.btnNext.setText(engine.isFinished() ? "See results" : "Next question");
        binding.btnNext.setVisibility(View.VISIBLE);

        setHintEnabled(false);
        updateFlagCounter();
        updateLives();

        // Bring the explanation and the Next button into view
        binding.scrollView.post(() -> {
            if (binding != null) binding.scrollView.fullScroll(View.FOCUS_DOWN);
        });
    }

    /** Hint: crosses out two wrong choices (once per game, costs 5 XP). */
    private void onHint() {
        if (binding == null || engine == null || answered) return;

        if (!engine.canUseHint()) {
            showMessage("No hints left!");
            return;
        }
        int[] removed = engine.useHint();
        if (removed == null) {
            showMessage("No hint is possible for this question.");
            return;
        }
        for (int index : removed) {
            optionButtons[index].setEnabled(false);
            optionButtons[index].setAlpha(0.3f);
        }
        setHintEnabled(false);
        showMessage("💡 " + removed.length + (removed.length == 1 ? " wrong choice" : " wrong choices")
                + " crossed out (-5 XP)");
    }

    /** "Next question" moves on; "See results" (after the last question or game over) ends the game. */
    private void onNext() {
        if (binding == null || engine == null || !answered) return;

        if (engine.isFinished()) {
            submitGame();
        } else {
            engine.nextQuestion();
            showQuestion();
        }
    }

    private void styleOption(MaterialButton button, @ColorRes int background, @ColorRes int text) {
        button.setBackgroundTintList(ColorStateList.valueOf(
                ContextCompat.getColor(requireContext(), background)));
        button.setTextColor(ContextCompat.getColor(requireContext(), text));
    }

    private void setHintEnabled(boolean enabled) {
        binding.btnHint.setEnabled(enabled);
        binding.btnHint.setAlpha(enabled ? 1f : 0.5f);
    }

    /**
     * Paints a red flag in the message after its question is answered.
     * Found: red background, white text. Missed: amber background (so the player sees where it was).
     */
    private void highlightFlag(ScamScenario.RedFlag flag, boolean found) {
        int start = flag.getStart();
        int end   = flag.getEnd();
        if (start < 0 || end <= start || end > spannableMessage.length()) return;

        if (found) {
            spannableMessage.setSpan(
                    new BackgroundColorSpan(ContextCompat.getColor(requireContext(), R.color.error_red)),
                    start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            spannableMessage.setSpan(new ForegroundColorSpan(Color.WHITE),
                    start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else {
            spannableMessage.setSpan(
                    new BackgroundColorSpan(ContextCompat.getColor(requireContext(), R.color.xp_gold)),
                    start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        binding.tvMessage.setText(spannableMessage);
    }

    // ── Game Submission ───────────────────────────────────────────

    /**
     * Ends the game, calculates the score, saves to Firestore,
     * and transitions to the result state.
     */
    private void submitGame() {
        if (binding == null || submitted) return;   // screen closed, or already finalized
        submitted = true;

        int xpEarned = engine.calculateXpEarned();
        saveScoreToFirestore(xpEarned);
        showResultScreen(xpEarned);
    }

    /**
     * Saves the Scam Lab score to Firestore.
     * Adds XP to the user and logs the play in a sub-collection.
     * (Same fields as the tap version: "mistakes" now counts wrong answers.)
     */
    private void saveScoreToFirestore(int xpEarned) {
        if (xpEarned <= 0) return;

        com.google.firebase.firestore.DocumentReference userRef =
                db.collection(Constants.COLLECTION_USERS).document(currentUserId);

        // Add XP
        userRef.update("xpPoints", FieldValue.increment(xpEarned));

        // Log the scam lab play
        userRef.collection("scamLabPlays")
                .add(new java.util.HashMap<String, Object>() {{
                    put("scenarioId", engine.getScenario().getScenarioId());
                    put("flagsFound", engine.getFoundCount());
                    put("totalFlags", engine.getTotalFlags());
                    put("mistakes",   engine.getMistakes());
                    put("xpEarned",   xpEarned);
                    put("playedAt",   FieldValue.serverTimestamp());
                }});
    }

    // ── Result Screen ─────────────────────────────────────────────

    /**
     * Populates and shows the result screen with:
     * - Result title (based on score %)
     * - Score: X/Y flags
     * - XP earned
     * - One explanation card per red flag
     */
    private void showResultScreen(int xpEarned) {
        // Fill result header
        binding.tvResultTitle.setText(engine.getResultTitle());
        String endReason = engine.getEndReason();
        binding.tvResultScore.setText(
                engine.getFoundCount() + " / " + engine.getTotalFlags() + " Red Flags Found"
                        + (endReason.isEmpty() ? "" : "\n" + endReason));
        binding.tvResultXp.setText("+" + xpEarned + " XP Earned");

        // Play Lottie animation
        binding.lottieResult.playAnimation();

        // Build one explanation card per flag
        binding.layoutFlagBreakdown.removeAllViews();
        for (ScamLabEngine.FlagResult flagResult : engine.getFlagResults()) {
            addFlagResultCard(flagResult);
        }

        showState(GameState.RESULT);

        binding.scrollView.post(() -> {
            if (binding != null) binding.scrollView.scrollTo(0, 0);
        });
    }

    /**
     * Inflates one item_flag_result.xml card and adds it to layoutFlagBreakdown.
     * Green check = found, red X = missed.
     */
    private void addFlagResultCard(ScamLabEngine.FlagResult flagResult) {
        View cardView = LayoutInflater.from(requireContext())
                .inflate(R.layout.item_flag_result, binding.layoutFlagBreakdown, false);

        ImageView imgStatus       = cardView.findViewById(R.id.imgFlagStatus);
        TextView  tvLabel         = cardView.findViewById(R.id.tvFlagLabel);
        TextView  tvExplanation   = cardView.findViewById(R.id.tvFlagExplanation);

        tvLabel.setText(flagResult.flag.getLabel());
        tvExplanation.setText(flagResult.flag.getExplanation());

        if (flagResult.wasFound) {
            imgStatus.setImageResource(R.drawable.ic_check_circle);
            imgStatus.setColorFilter(
                    ContextCompat.getColor(requireContext(), R.color.guardian_green));
            tvLabel.setTextColor(
                    ContextCompat.getColor(requireContext(), R.color.guardian_green));
        } else {
            imgStatus.setImageResource(R.drawable.ic_cancel);
            imgStatus.setColorFilter(
                    ContextCompat.getColor(requireContext(), R.color.error_red));
        }

        binding.layoutFlagBreakdown.addView(cardView);
    }

    // ── UI Helpers ────────────────────────────────────────────────

    private void updateFlagCounter() {
        int found = engine.getFoundCount();
        int total = engine.getTotalFlags();
        binding.tvFlagCount.setText("🚩 Red Flags: " + found + " / " + total);

        // Update progress bar
        int progress = total > 0 ? (found * 100) / total : 0;
        binding.progressFlags.setProgress(progress, true);
    }

    /** ❤️❤️ → ❤️🖤 → 🖤🖤 : lives left (a wrong answer costs one). */
    private void updateLives() {
        StringBuilder hearts = new StringBuilder();
        for (int i = 0; i < ScamLabEngine.MAX_MISTAKES; i++) {
            hearts.append(i < engine.getLivesLeft() ? "❤️" : "🖤");
        }
        binding.tvLives.setText(hearts.toString());
    }

    /** A short message at the bottom of the screen (used for hint feedback). */
    private void showMessage(String message) {
        if (binding == null) return;
        Snackbar.make(binding.getRoot(), message, Snackbar.LENGTH_SHORT).show();
    }

    // Game screen states
    private enum GameState { LOADING, PLAYING, RESULT }

    private void showState(GameState state) {
        binding.progressBar.setVisibility(
                state == GameState.LOADING ? View.VISIBLE : View.GONE);
        binding.layoutGame.setVisibility(
                state == GameState.PLAYING ? View.VISIBLE : View.GONE);
        binding.layoutResult.setVisibility(
                state == GameState.RESULT ? View.VISIBLE : View.GONE);
    }

    // ── Demo Scenario (used when Firestore is empty) ──────────────

    /**
     * A hardcoded demo scenario used as a fallback when Firestore has no published scenarios.
     *
     * Red flags are given by their exact words, and the game locates them in the message itself
     * (see ScamLabEngine.resolveFlagPositions). Every red flag becomes one multiple-choice
     * question; the wrong choices are cut from the harmless parts of this same message.
     *
     * To add scenarios to Firestore (collection "scam_scenarios", published = true), copy this shape:
     *   message, title, category, scenarioType, senderLabel, xpReward, and redFlags: an array of
     *   {text: "exact words", label: "...", explanation: "..."}
     * (Or use Admin → Content → Scam Lab, which writes exactly this shape.)
     */
    private ScamScenario buildDemoScenario() {
        ScamScenario s = new ScamScenario();
        s.setTitle("Suspicious Bank SMS");
        s.setCategory("Phishing");
        s.setScenarioType("sms");
        s.setSenderLabel("Vietcombank");
        s.setXpReward(Constants.XP_PER_SCAM_LAB);

        String msg =
                "Tài khoản VCB của bạn đã bị khóa. " +
                        "Truy cập http://vcb-secure.tk/verify " +
                        "để xác minh ngay. " +
                        "Nhập mã OTP: 482910 để xác nhận. " +
                        "Hỗ trợ: 1900.fake.vietcombank.com";
        s.setMessage(msg);

        List<ScamScenario.RedFlag> flags = new ArrayList<>();

        flags.add(makeFlag("http://vcb-secure.tk/verify", "Fake Domain",
                "\"vcb-secure.tk\" is NOT a real Vietcombank domain. " +
                        "The real domain is vietcombank.com.vn. " +
                        ".tk domains are free and commonly used by scammers."));

        flags.add(makeFlag("Nhập mã OTP: 482910", "OTP in Message",
                "Real banks NEVER send your OTP inside an SMS. " +
                        "An OTP is a one-time password YOU generate or receive to log in — " +
                        "any message containing an OTP is asking you to confirm a transaction " +
                        "you didn't make."));

        flags.add(makeFlag("1900.fake.vietcombank.com", "Fake Support URL",
                "The support link contains \"fake\" in the domain and is not " +
                        "an official Vietcombank address. Scammers insert bank names " +
                        "into fake URLs to look legitimate."));

        s.setRedFlags(flags);
        return s;
    }

    /** A red flag identified by its exact words; the engine finds its position in the message. */
    private ScamScenario.RedFlag makeFlag(String exactText, String label, String explanation) {
        ScamScenario.RedFlag flag = new ScamScenario.RedFlag();
        flag.setText(exactText);
        flag.setLabel(label);
        flag.setExplanation(explanation);
        return flag;
    }

    // ── Cleanup ───────────────────────────────────────────────────

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        binding = null;
    }
}
