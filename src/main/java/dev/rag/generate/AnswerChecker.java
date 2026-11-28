package dev.rag.generate;

import dev.rag.core.AnswerRecord;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class AnswerChecker {
    private static final Pattern MARKER = Pattern.compile("\\[\\d+\\]");
    private static final Pattern NUMBER = Pattern.compile("\\d+(\\.\\d+)?%?");

    public CheckReport check(AnswerRecord answer, ContextAssembler.AssemblyResult assembly) {
        Objects.requireNonNull(answer, "answer");
        Objects.requireNonNull(assembly, "assembly");
        if (answer.refused()) {
            return new CheckReport(true, List.of(), List.of(), List.of(), List.of());
        }

        Map<String, String> entries = new LinkedHashMap<>();
        for (ContextAssembler.ContextEntry entry : assembly.entries()) {
            entries.put(entry.marker(), entry.text());
        }
        Set<String> badMarkers = new LinkedHashSet<>();
        Matcher markers = MARKER.matcher(answer.answer());
        while (markers.find()) {
            if (!entries.containsKey(markers.group())) {
                badMarkers.add(markers.group());
            }
        }

        List<String> uncited = new ArrayList<>();
        for (String sentence : sentences(answer.answer())) {
            if (sentence.length() >= 10 && !MARKER.matcher(sentence).find()) {
                uncited.add(sentence);
            }
        }

        Set<String> referenceNumbers = new LinkedHashSet<>();
        for (AnswerRecord.Citation citation : answer.citations()) {
            String source = entries.get(citation.marker());
            if (source != null) {
                collectNumbers(source, referenceNumbers);
            }
        }
        Set<String> answerNumbers = new LinkedHashSet<>();
        // 引用编号不是事实数字，避免把 [1] 误报为答案中的数字。
        collectNumbers(MARKER.matcher(answer.answer()).replaceAll(""), answerNumbers);
        List<String> hard = new ArrayList<>();
        List<String> soft = new ArrayList<>();
        for (String number : answerNumbers) {
            if (referenceNumbers.contains(number)) continue;
            if (number.contains(".") || number.endsWith("%")
                    || new BigInteger(number).compareTo(BigInteger.TEN) >= 0) {
                hard.add(number);
            } else {
                soft.add(number);
            }
        }
        return new CheckReport(badMarkers.isEmpty(), new ArrayList<>(badMarkers), uncited, hard, soft);
    }

    private void collectNumbers(String text, Set<String> result) {
        Matcher numbers = NUMBER.matcher(text);
        while (numbers.find()) result.add(numbers.group());
    }

    private List<String> sentences(String answer) {
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < answer.length(); i++) {
            char c = answer.charAt(i);
            current.append(c);
            if (c != '。' && c != '！' && c != '？') continue;
            // 标点后的相邻 [n] 仍属于前一句，避免误报常见引用格式。
            int cursor = i + 1;
            while (cursor < answer.length()) {
                int markerStart = cursor;
                while (markerStart < answer.length() && Character.isWhitespace(answer.charAt(markerStart))) markerStart++;
                Matcher marker = MARKER.matcher(answer);
                marker.region(markerStart, answer.length());
                if (!marker.lookingAt()) break;
                current.append(answer, cursor, marker.end());
                cursor = marker.end();
            }
            i = cursor - 1;
            String sentence = current.toString().strip();
            if (!sentence.isEmpty()) result.add(sentence);
            current.setLength(0);
        }
        String tail = current.toString().strip();
        if (!tail.isEmpty()) result.add(tail);
        return result;
    }

    public record CheckReport(boolean markersValid, List<String> badMarkers, List<String> uncitedSentences,
                              List<String> missingNumbersHard, List<String> missingNumbersSoft) {
        public CheckReport {
            badMarkers = List.copyOf(badMarkers);
            uncitedSentences = List.copyOf(uncitedSentences);
            missingNumbersHard = List.copyOf(missingNumbersHard);
            missingNumbersSoft = List.copyOf(missingNumbersSoft);
        }
    }
}
