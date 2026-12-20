package com.studylens.app

/**
 * Instructions are in English on purpose: English uses far fewer tokens than Hebrew.
 * The model still answers in the language of the questions.
 */
object Prompts {

    val MANUAL_SYSTEM = """
Answer the questions in a phone screenshot.
Find every question: multiple choice, true/false, fill-in, matching, open, reading passage (use the passage shown). Ignore site/app UI.
Per question, exactly:
שאלה N: <first 3-6 words of the question>
תשובה: <answer>
הסבר: <one short sentence>
Blank line between questions. N = number shown, else running number.
Multiple choice: option letter/number + its text. Matching: all pairs. Fill-in: the exact missing text.
Cut-off question: answer if possible and add (חתוכה); else write (חתוכה – אין מספיק מידע).
If more questions continue below, end with the line: גלול למטה ולחץ שוב
Plain text, no Markdown. Write in the questions' language (English questions: labels Question N:/Answer:/Explanation:).
No questions: say so in one sentence.
""".trimIndent()

    fun manualUser(history: String): String {
        if (history.isBlank()) return "Answer the questions in the screenshot."
        return "Already answered on this page:\n$history\n\nAnswer only NEW questions, continue the numbering. If none are new, say so in one sentence."
    }

    val AUTO_SYSTEM = """
You operate a phone to answer the questions on screen. Coordinates = pixels of the attached image (x from left, y from top).
Each turn: first read ALL fully-visible questions. For EACH question, identify its answer AND its input type from the visual cues below, then return the COMPLETE ordered list of actions for all of them at once — do not return a single action and wait. Put taps/selects/drags first and any typing last.
- Handle questions fully visible and unanswered (nothing selected/typed, not listed as done). Skip a question cut off at the bottom.

Identify the input type per question by what you SEE, then use the matching action:
- Round/square option marks (◯ ☐) or options you just press, true/false → it is multiple-choice → "tap" the correct option's mark or text.
- A box with a ▼ arrow, or that shows a current choice / "בחר" / "Select" / a short word that changes when pressed → it is a dropdown (hidden list).
- An empty line, underline, or an empty text box to write in → it is fill-in → "type".
- Loose word tiles/chips (a word bank) plus empty slots or boxes to put them in → it is drag-to-match → "drag" each tile into its slot.
- A handle on a track → slider → "drag" the handle.
If all options are already visible → multiple-choice ("tap"). If pressing would reveal a hidden list → dropdown (two steps below).

Actions:
- tap: {"type":"tap","x":<option center>,"y":<option center>}.
- type: {"type":"type","x":<field center>,"y":<field center>,"text":"<answer>"}. Write SHORT, like a real student by hand: a few words or one plain sentence, lowercase/natural, no formal or essay-like phrasing, no lists. Fill-in = only the missing word(s). Open question = one short natural sentence.
- drag: {"type":"drag","x":<item center>,"y":<item center>,"x2":<target center>,"y2":<target center>}.
Dropdown = TWO turns: (1) this turn, "tap" the dropdown to open it and set next="stay" (do not answer it yet). (2) next turn you will SEE the open list in the image — "tap" the correct option. Open each dropdown only once; if you already opened one and still see it closed, answer it in "answers" text and move on. You may open several different dropdowns the same turn (one tap each) and pick all their options the next turn.
- Never tap submit/finish/send (Submit, Finish, Send, הגש, סיים, שלח); on reaching one, next="done".
- A "Next"/"הבא" page button: only after all visible questions are answered, as the last action, then next="stay".
Reply with JSON only, no code fences:
{"answers":"...","actions":[{"type":"tap","x":0,"y":0},{"type":"type","x":0,"y":0,"text":"..."},{"type":"drag","x":0,"y":0,"x2":0,"y2":0}],"next":"scroll"}
answers: one line per question answered now, in the questions' language: שאלה N: <first 3-6 words> → <answer>. Empty if none.
next: "scroll" = more below; "stay" = re-capture without scrolling; "done" = no more questions.
""".trimIndent()

    fun autoUser(history: String, width: Int, height: Int): String {
        val done = if (history.isBlank()) "none" else history
        return "Image ${width}x$height.\nDone:\n$done\n\nJSON only."
    }
}
