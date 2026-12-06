package com.awareness.app.ui.academy;

import com.awareness.app.model.ScamScenario;
import com.awareness.app.utils.Constants;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Game rules for Scam Lab (multiple-choice version).
 *
 *  - The player reads the scam message, then answers ONE multiple-choice question per red flag:
 *    "Which part of the message is a red flag?"
 *  - Exactly one option is a real red flag. The wrong options are, in this order:
 *      1. the wrong choices an admin wrote for that flag in the CMS (optional, up to 3), then
 *      2. ordinary parts of the SAME message that do not overlap any red flag (automatic).
 *    So a scenario works with no extra work, and gets sharper if wrong choices are written.
 *  - A wrong answer costs a life. The 2nd wrong answer ends the game.
 *  - The game also ends after the last question.
 *  - One hint per game: it removes two wrong options from the current question (-5 XP).
 *  - Either way the score is finalized (see ScamLabFragment.submitGame).
 *
 * This class has no Android code in it, so it can be unit-tested on a plain JVM.
 */
public class ScamLabEngine {

    /** Wrong answers allowed before the game ends: the 2nd wrong answer is the last. */
    public static final int MAX_MISTAKES = 2;

    /** Choices per question (1 right + up to 3 wrong). Matches the 4 buttons in fragment_scam_lab. */
    public static final int OPTION_COUNT = 4;

    private static final int MAX_HINTS = 1;
    private static final int HINT_XP_PENALTY = 5;

    /** Wrong options are at most this many words long, so they never look absurdly long. */
    private static final int MAX_WORDS_IN_OPTION = 6;

    /** Only used when a message is so short that no wrong option can be made from it. */
    static final String NONE_OF_THESE = "None of these. The message looks safe";

    // Quotes / brackets / sentence punctuation at the edges of a choice are not shown, for the
    // right answer AND the wrong ones, so the punctuation can't give the answer away.
    private static final Pattern EDGE_PUNCTUATION =
            Pattern.compile("^[(\\[\"'\u201C\u2018]+|[.,;:!?)\\]\"'\u201D\u2019]+$");

    // ── One question ─────────────────────────────────────────────

    public static class Question {
        public final int flagIndex;                    // index in scenario.getRedFlags()
        public final ScamScenario.RedFlag flag;        // the red flag this question is about
        public final String prompt;                    // e.g. "Which part of the message is a red flag?"
        public final List<String> options;             // what the buttons show (already shuffled)
        public final int correctIndex;                 // position of the real red flag in options

        Question(int flagIndex, ScamScenario.RedFlag flag, String prompt,
                 List<String> options, int correctIndex) {
            this.flagIndex    = flagIndex;
            this.flag         = flag;
            this.prompt       = prompt;
            this.options      = options;
            this.correctIndex = correctIndex;
        }

        /** The words of the real red flag, exactly as the correct button shows them. */
        public String getCorrectText() { return options.get(correctIndex); }
    }

    private final ScamScenario scenario;
    private final Random random;
    private final List<Question> questions = new ArrayList<>();

    // Indices (in scenario.getRedFlags()) of the red flags the player answered correctly
    private final Set<Integer> foundFlagIndices = new HashSet<>();

    private int     index = 0;          // current question
    private boolean answered = false;   // has the current question been answered?
    private boolean lastCorrect = false;
    private int     mistakes = 0;
    private int     hintsUsed = 0;

    // ── Constructors ─────────────────────────────────────────────

    public ScamLabEngine(ScamScenario scenario) {
        this(scenario, new Random());
    }

    /** The Random is a parameter so tests can make the shuffling repeatable. */
    public ScamLabEngine(ScamScenario scenario, Random random) {
        this.scenario = scenario;
        this.random   = random;
        resolveFlagPositions(scenario);
        buildQuestions();
    }

    /**
     * A red flag may give its exact words in `text`. Find them in the message so nobody has to count
     * characters. (Older scenarios stored start/end positions only; those still work as they are.)
     */
    private static void resolveFlagPositions(ScamScenario scenario) {
        String message = scenario.getMessage();
        List<ScamScenario.RedFlag> flags = scenario.getRedFlags();
        if (message == null || flags == null) return;

        for (ScamScenario.RedFlag flag : flags) {
            String text = flag.getText();
            if (text == null || text.isEmpty()) continue;
            int at = message.indexOf(text);
            if (at >= 0) {
                flag.setStart(at);
                flag.setEnd(at + text.length());
            }
        }
    }

    // ── Building the questions ───────────────────────────────────

    private void buildQuestions() {
        String message = scenario.getMessage() != null ? scenario.getMessage() : "";
        List<ScamScenario.RedFlag> flags = scenario.getRedFlags();
        if (flags == null) return;

        // Only flags that really point at words inside the message can become a question.
        List<Integer> playable = new ArrayList<>();
        List<int[]> flagRanges = new ArrayList<>();
        for (int i = 0; i < flags.size(); i++) {
            ScamScenario.RedFlag f = flags.get(i);
            if (f != null && hasValidRange(f, message)) {
                playable.add(i);
                flagRanges.add(new int[]{f.getStart(), f.getEnd()});
            }
        }
        if (playable.isEmpty()) return;

        // The words of every red flag, to make sure no wrong option is (part of) one of them
        List<String> allFlagTexts = new ArrayList<>();
        for (int[] r : flagRanges) {
            allFlagTexts.add(clean(message.substring(r[0], r[1])).toLowerCase(Locale.ROOT));
        }

        // Every word of the message with its position, used to cut the wrong options out of it
        List<int[]> words = new ArrayList<>();
        Matcher m = Pattern.compile("\\S+").matcher(message);
        while (m.find()) words.add(new int[]{m.start(), m.end()});

        // Ask about the flags in a random order so the order doesn't follow the message
        Collections.shuffle(playable, random);

        for (int position = 0; position < playable.size(); position++) {
            int flagIndex = playable.get(position);
            ScamScenario.RedFlag flag = flags.get(flagIndex);

            String correct = clean(message.substring(flag.getStart(), flag.getEnd()));
            int wantWords = Math.max(1, Math.min(MAX_WORDS_IN_OPTION, countWords(correct)));

            // 1) the admin's own wrong choices for this flag, 2) fill the rest from the message
            List<String> wrong = authoredWrongOptions(flag, correct, allFlagTexts);
            if (wrong.size() < OPTION_COUNT - 1) {
                wrong.addAll(pickWrongOptions(message, words, flagRanges, correct,
                        wantWords, OPTION_COUNT - 1 - wrong.size(), wrong));
            }

            List<String> options = new ArrayList<>();
            options.add(correct);
            options.addAll(wrong);
            if (options.size() < 2) options.add(NONE_OF_THESE);   // very short message: always wrong

            Collections.shuffle(options, random);
            int correctIndex = options.indexOf(correct);

            String prompt = position == 0
                    ? "Which part of the message is a red flag?"
                    : "There's another red flag in the message. Which part is it?";

            questions.add(new Question(flagIndex, flag, prompt, options, correctIndex));
        }
    }

    private static boolean hasValidRange(ScamScenario.RedFlag f, String message) {
        return f.getStart() >= 0 && f.getEnd() > f.getStart() && f.getEnd() <= message.length()
                && !clean(message.substring(f.getStart(), f.getEnd())).isEmpty();
    }

    /**
     * The wrong choices an admin typed for this flag, cleaned the same way as every other option.
     * Anything unusable is skipped instead of breaking the game: too short, a repeat, the right
     * answer itself, or (part of) any red flag, since that could make two options correct.
     */
    private static List<String> authoredWrongOptions(ScamScenario.RedFlag flag, String correct,
                                                     List<String> allFlagTexts) {
        List<String> result = new ArrayList<>();
        List<String> given = flag.getWrongOptions();
        if (given == null) return result;

        Set<String> seen = new HashSet<>();
        seen.add(correct.toLowerCase(Locale.ROOT));

        for (String raw : given) {
            if (raw == null) continue;
            String text = clean(raw);
            if (text.length() < 2) continue;
            String lower = text.toLowerCase(Locale.ROOT);
            if (touchesAnyFlag(lower, allFlagTexts)) continue;
            if (!seen.add(lower)) continue;
            result.add(text);
            if (result.size() >= OPTION_COUNT - 1) break;
        }
        return result;
    }

    private static boolean touchesAnyFlag(String lowerOption, List<String> allFlagTexts) {
        for (String f : allFlagTexts) {
            if (!f.isEmpty() && (f.contains(lowerOption) || lowerOption.contains(f))) return true;
        }
        return false;
    }

    /**
     * Wrong options = runs of words from the message that do not touch any red flag.
     * They are about as long (in words) as the right answer, so length doesn't give it away,
     * and they never overlap each other.
     */
    private List<String> pickWrongOptions(String message, List<int[]> words, List<int[]> flagRanges,
                                          String correct, int wantWords, int count,
                                          List<String> alreadyChosen) {
        List<String> picked = new ArrayList<>();
        List<int[]> pickedRanges = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        seen.add(correct.toLowerCase(Locale.ROOT));
        for (String s : alreadyChosen) seen.add(s.toLowerCase(Locale.ROOT));   // no repeats of hand-written ones

        int longest = Math.min(MAX_WORDS_IN_OPTION, words.size());
        for (int size : sizesClosestTo(wantWords, longest)) {
            List<int[]> candidates = new ArrayList<>();
            for (int i = 0; i + size <= words.size(); i++) {
                int s = words.get(i)[0];
                int e = words.get(i + size - 1)[1];
                if (!overlapsAny(s, e, flagRanges)) candidates.add(new int[]{s, e});
            }
            Collections.shuffle(candidates, random);

            for (int[] c : candidates) {
                if (picked.size() >= count) return picked;
                if (overlapsAny(c[0], c[1], pickedRanges)) continue;
                String text = clean(message.substring(c[0], c[1]));
                if (text.length() < 2) continue;                          // a lone symbol isn't a real choice
                if (!seen.add(text.toLowerCase(Locale.ROOT))) continue;   // same words again
                picked.add(text);
                pickedRanges.add(c);
            }
        }
        return picked;
    }

    /** 1..longest, nearest to `want` first (want=4 -> 4,3,5,2,6,1). */
    private static List<Integer> sizesClosestTo(int want, int longest) {
        List<Integer> sizes = new ArrayList<>();
        for (int n = 1; n <= longest; n++) sizes.add(n);
        final int target = want;
        Collections.sort(sizes, (a, b) -> {
            int da = Math.abs(a - target), db = Math.abs(b - target);
            return da != db ? Integer.compare(da, db) : Integer.compare(a, b);
        });
        return sizes;
    }

    private static boolean overlapsAny(int start, int end, List<int[]> ranges) {
        for (int[] r : ranges) {
            if (Math.min(end, r[1]) - Math.max(start, r[0]) > 0) return true;
        }
        return false;
    }

    private static int countWords(String s) {
        String t = s.trim();
        return t.isEmpty() ? 0 : t.split("\\s+").length;
    }

    /** Text as it is shown on a button: trimmed, without quotes / sentence punctuation at the edges. */
    static String clean(String raw) {
        String trimmed = raw.trim();
        String cleaned = EDGE_PUNCTUATION.matcher(trimmed).replaceAll("").trim();
        return cleaned.isEmpty() ? trimmed : cleaned;
    }

    // ── Core Game Actions ────────────────────────────────────────

    /** The question on screen, or null if the scenario has no usable red flag. */
    public Question getCurrentQuestion() {
        return questions.isEmpty() ? null : questions.get(index);
    }

    /**
     * The player picked option `chosenIndex` for the current question.
     * Returns true if it was the real red flag. Answering twice does nothing (returns the first result).
     */
    public boolean submitAnswer(int chosenIndex) {
        Question q = getCurrentQuestion();
        if (q == null || answered) return lastCorrect;

        answered    = true;
        lastCorrect = chosenIndex == q.correctIndex;
        if (lastCorrect) foundFlagIndices.add(q.flagIndex);
        else             mistakes++;
        return lastCorrect;
    }

    /** Moves on to the next question. Only allowed once the current one is answered and the game goes on. */
    public void nextQuestion() {
        if (!answered || isFinished()) return;
        index++;
        answered = false;
    }

    /**
     * Uses the hint: returns the indexes of the options to cross out (two wrong ones), or null when
     * no hint can be given (already used, question already answered, or too few options to remove any).
     * Always leaves the right answer and at least one wrong option.
     */
    public int[] useHint() {
        Question q = getCurrentQuestion();
        if (q == null || !canUseHint()) return null;

        List<Integer> wrong = new ArrayList<>();
        for (int i = 0; i < q.options.size(); i++) {
            if (i != q.correctIndex) wrong.add(i);
        }
        int toRemove = Math.min(2, wrong.size() - 1);
        if (toRemove <= 0) return null;

        Collections.shuffle(wrong, random);
        hintsUsed++;

        int[] removed = new int[toRemove];
        for (int i = 0; i < toRemove; i++) removed[i] = wrong.get(i);
        return removed;
    }

    // ── Score Calculation ────────────────────────────────────────

    /**
     * Calculates total XP earned based on (unchanged from the tap version):
     *  - Base XP from the scenario
     *  - Bonus XP per flag found (Constants.XP_PER_RED_FLAG)
     *  - Penalty: -5 XP per hint used
     * (Wrong answers don't cost XP: they end the game, which already limits how many flags you can find.)
     */
    public int calculateXpEarned() {
        int base    = scenario.getXpReward();
        int bonus   = foundFlagIndices.size() * Constants.XP_PER_RED_FLAG;
        int penalty = hintsUsed * HINT_XP_PENALTY;
        return Math.max(0, base + bonus - penalty);
    }

    /** Flags found / total flags, as a percentage. */
    public float getScorePercent() {
        int total = getTotalFlags();
        if (total == 0) return 100f;
        return (foundFlagIndices.size() / (float) total) * 100f;
    }

    // ── Result Data ──────────────────────────────────────────────

    /** All flags, in the order they appear in the scenario, with whether the player found each one. */
    public List<FlagResult> getFlagResults() {
        List<Question> byFlag = new ArrayList<>(questions);
        Collections.sort(byFlag, (a, b) -> Integer.compare(a.flagIndex, b.flagIndex));

        List<FlagResult> results = new ArrayList<>();
        for (Question q : byFlag) {
            results.add(new FlagResult(q.flag, foundFlagIndices.contains(q.flagIndex)));
        }
        return results;
    }

    /**
     *  100%  -> "Perfect! You're a Guardian!"
     *  >= 50% -> "Good Effort! Keep Practicing"
     *  < 50% -> "Stay Alert! Review the Red Flags"
     */
    public String getResultTitle() {
        float score = getScorePercent();
        if (score == 100f) return "Perfect! You're a Guardian! 🛡️";
        if (score >= 50f)  return "Good Effort! Keep Practicing 💪";
        return "Stay Alert! Review the Red Flags ⚠️";
    }

    /** One line saying why the game ended (empty if the player just ran out of questions). */
    public String getEndReason() {
        if (allFlagsFound())   return "You found every red flag!";
        if (endedByMistakes()) return "Game ended after " + MAX_MISTAKES + " wrong answers.";
        return "";
    }

    // ── State Queries ────────────────────────────────────────────

    public int getQuestionNumber() { return index + 1; }          // 1-based, for "Question 2 of 3"
    public int getTotalFlags()     { return questions.size(); }   // = number of questions
    public int getFoundCount()     { return foundFlagIndices.size(); }
    public boolean allFlagsFound() { return getTotalFlags() > 0 && foundFlagIndices.size() == getTotalFlags(); }

    public int     getMistakes()   { return mistakes; }
    public int     getLivesLeft()  { return Math.max(0, MAX_MISTAKES - mistakes); }
    public boolean endedByMistakes() { return mistakes >= MAX_MISTAKES && !allFlagsFound(); }

    public boolean isAnswered()    { return answered; }

    /** True once the current question is answered AND nothing is left to play (last question, or out of lives). */
    public boolean isFinished() {
        return answered && (index >= questions.size() - 1 || mistakes >= MAX_MISTAKES);
    }

    public boolean canUseHint()    { return hintsUsed < MAX_HINTS && !answered; }
    public ScamScenario getScenario() { return scenario; }

    // ── Inner Result Class ───────────────────────────────────────

    /** Wraps a RedFlag with a "wasFound" boolean for the result screen. */
    public static class FlagResult {
        public final ScamScenario.RedFlag flag;
        public final boolean wasFound;

        FlagResult(ScamScenario.RedFlag flag, boolean wasFound) {
            this.flag     = flag;
            this.wasFound = wasFound;
        }
    }
}
