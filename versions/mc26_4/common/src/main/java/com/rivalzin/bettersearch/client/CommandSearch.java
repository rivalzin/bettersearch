package com.rivalzin.bettersearch.client;

import net.minecraft.commands.SuggestionBox;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.rivalzin.bettersearch.BetterSearch;
import com.rivalzin.bettersearch.core.CommandAliases;
import com.rivalzin.bettersearch.core.CommandFuzzy;
import com.rivalzin.bettersearch.core.QuickMatcher;
import com.rivalzin.bettersearch.core.SearchSettings;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.GameProfileArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.blocks.BlockPredicateArgument;
import net.minecraft.commands.arguments.blocks.BlockStateArgument;
import net.minecraft.commands.arguments.item.ItemArgument;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

public final class CommandSearch {

    private static final int MIN_WORD_LENGTH = 2;

    private static volatile boolean correctionOffered;

    private CommandSearch() {
    }

    public static boolean isEnabled() {
        SearchSettings settings = BetterSearchClient.settings();
        return BetterSearchClient.isEnabled()

                && (settings.searchPlayerNames || settings.searchCommandItems
                    || settings.fixCommandErrors || settings.fixVersionNames);
    }

    private static final Style STUCK = Style.EMPTY.withColor(ChatFormatting.RED);

    private static final Style FIXABLE = Style.EMPTY.withColor(ChatFormatting.GOLD);

    public static Style unparsedStyle() {
        SearchSettings settings = BetterSearchClient.settings();
        return correctionOffered
                && BetterSearchClient.isEnabled()
                && (settings.fixCommandErrors || settings.fixVersionNames)
                ? FIXABLE : STUCK;
    }

    public static Suggestions augmentCommand(ParseResults<SuggestionContext> parse,
                                             int cursor, Suggestions original) {
        try {
            SearchSettings settings = BetterSearchClient.settings();
            if (!isEnabled() || parse == null || original == null) {
                return original;
            }
            String input = parse.getReader().getString();
            int safeCursor = Math.max(0, Math.min(cursor, input.length()));

            com.mojang.brigadier.context.SuggestionContext<SuggestionContext> context =
                    parse.getContext().findSuggestionContext(safeCursor);
            int start = Math.max(0, Math.min(context.startPos, safeCursor));
            int partyStart = partyTargetStart(input, safeCursor);
            boolean partyTarget = partyStart >= 0;
            if (partyTarget) {
                start = Math.max(start, partyStart);
            }
            String word = input.substring(start, safeCursor);
            if (word.length() < MIN_WORD_LENGTH) {
                return original;
            }

            boolean wantsItems = false;
            boolean wantsBlocks = false;
            boolean wantsPlayers = false;
            for (CommandNode<SuggestionContext> child : context.parent.getChildren()) {
                if (child instanceof ArgumentCommandNode<?, ?> argument) {
                    ArgumentType<?> type = argument.getType();
                    if (isItemLike(type)) {
                        wantsItems = true;
                    } else if (isBlockLike(type)) {
                        wantsBlocks = true;
                    } else if (isPlayerLike(type)) {
                        wantsPlayers = true;
                    }
                }
            }

            List<String> additions = new ArrayList<>();
            if ((wantsItems || wantsBlocks) && settings.searchCommandItems) {
                List<Identifier> ids = wantsItems
                        ? CommandItemIndex.search(word)
                        : CommandItemIndex.searchBlocks(word);
                if (ids != null) {
                    for (Identifier id : ids) {
                        additions.add(id.toString());
                    }
                }
            }
            if ((wantsPlayers || partyTarget) && settings.searchPlayerNames) {
                additions.addAll(matchNames(onlinePlayerNames(), word, settings));
            }
            return merge(original, additions, start, safeCursor, settings);
        } catch (Exception | LinkageError t) {
            com.rivalzin.bettersearch.FailurePolicy.rethrowFatal(t);
            BetterSearch.LOGGER.debug("[{}] command suggestions unchanged: {}",
                    BetterSearch.MOD_NAME, t.toString());
            return original;
        }
    }

    public static CompletableFuture<Suggestions> augmentCommandAsync(
            ParseResults<SuggestionContext> parse, int cursor, Suggestions original) {
        return augmentCommandAsync(parse, cursor, original, () -> true);
    }

    public static CompletableFuture<Suggestions> augmentCommandAsync(
            ParseResults<SuggestionContext> parse, int cursor, Suggestions original, BooleanSupplier isCurrent) {
        if (!isCurrent.getAsBoolean()) {
            return CompletableFuture.completedFuture(original);
        }
        try {
            Suggestions merged = augmentCommand(parse, cursor, original);
            SearchSettings settings = BetterSearchClient.settings();
            if (merged == null || !merged.isEmpty() || parse == null
                    || !BetterSearchClient.isEnabled()
                    || (!settings.fixCommandErrors && !settings.fixVersionNames)) {
                correctionOffered = false;
                return CompletableFuture.completedFuture(merged == null ? original : merged);
            }
            return correct(parse, cursor, merged, isCurrent);
        } catch (Exception | LinkageError t) {
            com.rivalzin.bettersearch.FailurePolicy.rethrowFatal(t);
            correctionOffered = false;
            BetterSearch.LOGGER.debug("[{}] command fix skipped: {}",
                    BetterSearch.MOD_NAME, t.toString());
            return CompletableFuture.completedFuture(original);
        }
    }

    private static CompletableFuture<Suggestions> correct(ParseResults<SuggestionContext> parse,
                                                          int cursor, Suggestions original, BooleanSupplier isCurrent) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.player == null) {
            correctionOffered = false;
            return CompletableFuture.completedFuture(original);
        }
        String input = parse.getReader().getString();
        int safeCursor = Math.max(0, Math.min(cursor, input.length()));

        int[] span = wrongWord(input, safeCursor, parse);
        if (span == null) {
            correctionOffered = false;
            return CompletableFuture.completedFuture(original);
        }
        final int start = span[0];
        final int end = span[1];
        final String word = input.substring(start, end);

        SuggestionBox dispatcher = minecraft.player.connection.commandSuggestions();
        StringReader reader = new StringReader(input.substring(0, start));
        if (reader.canRead() && reader.peek() == '/') {
            reader.skip();
        }
        SuggestionBox.Result stub =
                dispatcher.parse(reader, minecraft.player.connection.getSuggestionsProvider());

        return stub.computeSuggestions(start)
                .handleAsync((pool, error) -> {
                    if (error != null) {
                        com.rivalzin.bettersearch.FailurePolicy.rethrowFatal(error);
                    }
                    if (!isCurrent.getAsBoolean()) {
                        return original;
                    }
                    if (error != null) {
                        correctionOffered = false;
                        return original;
                    }
                    try {
                        return build(word, start, end, pool, original);
                    } catch (Exception | LinkageError failure) {
                        com.rivalzin.bettersearch.FailurePolicy.rethrowFatal(failure);
                        correctionOffered = false;
                        return original;
                    }
                }, minecraft);
    }
    private static final int MAX_NAME_SWAPS = 4;

    public static String rewriteOnSend(String input) {
        try {
            if (input == null || input.length() < 2 || input.charAt(0) != '/'
                    || !BetterSearchClient.isEnabled()
                    || !BetterSearchClient.settings().fixVersionNames) {
                return input;
            }
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft == null || minecraft.player == null) {
                return input;
            }
            SuggestionBox dispatcher = minecraft.player.connection.commandSuggestions();
            SuggestionContext source = minecraft.player.connection.getSuggestionsProvider();
            String line = input;
            for (int pass = 0; pass < MAX_NAME_SWAPS; pass++) {
                ParseResults<SuggestionContext> parse = parseLine(dispatcher, source, line);
                if (parse.getExceptions().isEmpty() && parse.getReader().getRemaining().trim().isEmpty()) {
                    return line;
                }
                String swapped = swapOneName(dispatcher, source, parse, line);
                if (swapped == null) {
                    return input;
                }
                line = swapped;
            }
            return input;
        } catch (Exception | LinkageError t) {
            com.rivalzin.bettersearch.FailurePolicy.rethrowFatal(t);
            BetterSearch.LOGGER.debug("[{}] line sent as typed: {}", BetterSearch.MOD_NAME, t.toString());
            return input;
        }
    }

    private static ParseResults<SuggestionContext> parseLine(
            SuggestionBox dispatcher,
            SuggestionContext source, String line) {
        StringReader reader = new StringReader(line);
        if (reader.canRead() && reader.peek() == '/') {
            reader.skip();
        }
        return dispatcher.parse(reader, source).parseResults();
    }

    private static String swapOneName(SuggestionBox dispatcher,
                                      SuggestionContext source,
                                      ParseResults<SuggestionContext> parse, String line) {
        int[] span = wrongWord(line, line.length(), parse);
        if (span == null) {
            return null;
        }
        StringReader reader = new StringReader(line.substring(0, span[0]));
        if (reader.canRead() && reader.peek() == '/') {
            reader.skip();
        }

        Suggestions pool = dispatcher.parse(reader, source)
                .computeSuggestions(span[0])
                .getNow(null);
        if (pool == null || pool.isEmpty()) {
            return null;
        }
        List<Suggestion> options = pool.getList();
        List<String> texts = new ArrayList<>(options.size());
        for (Suggestion option : options) {
            texts.add(option.getText());
        }
        List<String> named = CommandAliases.matches(line.substring(span[0], span[1]), texts);

        if (named.size() != 1) {
            return null;
        }
        return line.substring(0, span[0]) + named.get(0) + line.substring(span[1]);
    }

    private static Suggestions build(String word, int start, int end,
                                     Suggestions pool, Suggestions original) {
        if (pool == null || pool.isEmpty()) {
            correctionOffered = false;
            return original;
        }
        List<Suggestion> options = pool.getList();
        List<String> texts = new ArrayList<>(options.size());
        for (Suggestion option : options) {
            texts.add(option.getText());
        }
        SearchSettings settings = BetterSearchClient.settings();
        int limit = settings.commandSuggestionLimit;
        List<String> chosen = new ArrayList<>();
        if (settings.fixVersionNames) {

            chosen.addAll(CommandAliases.matches(word, texts));
            for (String near : CommandAliases.starting(word, texts)) {
                if (!chosen.contains(near)) {
                    chosen.add(near);
                }
            }
        }
        if (settings.fixCommandErrors) {
            for (String guess : CommandFuzzy.best(word, texts, limit)) {
                if (!chosen.contains(guess)) {
                    chosen.add(guess);
                }
            }
        }
        if (chosen.size() > limit) {
            chosen = chosen.subList(0, limit);
        }
        if (chosen.isEmpty()) {
            correctionOffered = false;
            return original;
        }
        StringRange range = StringRange.between(start, end);
        List<Suggestion> corrected = new ArrayList<>(chosen.size());
        for (String text : chosen) {
            corrected.add(new Suggestion(range, text));
        }
        correctionOffered = true;
        return new Suggestions(range, corrected);
    }

    private static int[] wrongWord(String input, int cursor, ParseResults<SuggestionContext> parse) {
        int at = cursor;
        int stopped = -1;
        Map<CommandNode<SuggestionContext>, CommandSyntaxException> errors = parse.getExceptions();
        if (errors != null && !errors.isEmpty()) {
            for (CommandSyntaxException error : errors.values()) {
                stopped = Math.max(stopped, error.getCursor());
            }
        } else if (!parse.getReader().getRemaining().isEmpty()) {

            stopped = parse.getReader().getCursor();
        }
        if (stopped >= 0) {
            at = Math.min(stopped, input.length());
        }
        int start = CommandFuzzy.wordStart(input, at);
        int end = Math.max(CommandFuzzy.wordEnd(input, at), Math.min(cursor, input.length()));
        if (end > input.length()) {
            end = input.length();
        }

        end = Math.min(end, CommandFuzzy.wordEnd(input, start));

        if (end <= start) {
            return null;
        }
        return new int[]{start, end};
    }

    public static Suggestions augmentChat(String input, int cursor, Suggestions original) {
        correctionOffered = false;
        try {
            SearchSettings settings = BetterSearchClient.settings();
            if (!BetterSearchClient.isEnabled() || !settings.searchPlayerNames || original == null) {
                return original;
            }
            int safeCursor = Math.max(0, Math.min(cursor, input.length()));
            int start = lastWordIndex(input, safeCursor);
            String word = input.substring(start, safeCursor);
            if (word.length() < MIN_WORD_LENGTH) {
                return original;
            }
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft == null || minecraft.player == null) {
                return original;
            }
            Collection<String> pool = minecraft.player.connection.getSuggestionsProvider().customTabSuggestions();
            return merge(original, matchNames(pool, word, settings), start, safeCursor, settings);
        } catch (Exception | LinkageError t) {
            com.rivalzin.bettersearch.FailurePolicy.rethrowFatal(t);
            BetterSearch.LOGGER.debug("[{}] chat suggestions unchanged: {}",
                    BetterSearch.MOD_NAME, t.toString());
            return original;
        }
    }

    private static boolean isItemLike(ArgumentType<?> type) {
        return type instanceof ItemArgument
                || type instanceof ItemPredicateArgument;
    }

    private static boolean isBlockLike(ArgumentType<?> type) {
        return type instanceof BlockStateArgument
                || type instanceof BlockPredicateArgument;
    }

    private static boolean isPlayerLike(ArgumentType<?> type) {
        return type instanceof EntityArgument
                || type instanceof GameProfileArgument
                || type instanceof ScoreHolderArgument;
    }

    private static final Set<String> PARTY_COMMANDS =
            Set.of("invite", "group", "grupo", "party");

    private static int partyTargetStart(String input, int cursor) {
        int begin = input.startsWith("/") ? 1 : 0;
        int space = input.indexOf(' ', begin);
        if (space < 0 || space >= cursor) {
            return -1;
        }
        if (!PARTY_COMMANDS.contains(input.substring(begin, space).toLowerCase(Locale.ROOT))) {
            return -1;
        }
        return input.lastIndexOf(' ', cursor - 1) + 1;
    }

    private static Collection<String> onlinePlayerNames() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.player == null) {
            return List.of();
        }
        return minecraft.player.connection.getSuggestionsProvider().onlinePlayerNames();
    }

    private static List<String> matchNames(Collection<String> pool, String word, SearchSettings settings) {
        QuickMatcher.Session session = new QuickMatcher.Session(word, settings);
        List<String> matched = new ArrayList<>();
        List<Integer> scores = new ArrayList<>();
        for (String candidate : pool) {
            int score = session.score(candidate);
            if (score != QuickMatcher.NO_MATCH) {
                int at = 0;
                while (at < scores.size() && scores.get(at) >= score) {
                    at++;
                }
                matched.add(at, candidate);
                scores.add(at, score);
            }
        }
        return matched;
    }

    private static Suggestions merge(Suggestions original, List<String> additions,
                                     int start, int cursor, SearchSettings settings) {
        if (additions.isEmpty()) {
            return original;
        }
        List<Suggestion> existing = original.getList();
        Set<String> seen = new HashSet<>(existing.size() + additions.size());
        for (Suggestion suggestion : existing) {
            seen.add(suggestion.getText());
        }

        StringRange range = StringRange.between(start, cursor);

        if (!existing.isEmpty() && !range.equals(original.getRange())) {
            return original;
        }
        List<Suggestion> merged = new ArrayList<>(existing);
        int added = 0;
        for (String text : additions) {
            if (added >= settings.commandSuggestionLimit) {
                break;
            }
            if (seen.add(text)) {
                merged.add(new Suggestion(range, text));
                added++;
            }
        }
        return added == 0 ? original : new Suggestions(range, merged);
    }

    private static int lastWordIndex(String text, int cursor) {
        int index = cursor;
        while (index > 0 && !Character.isWhitespace(text.charAt(index - 1))) {
            index--;
        }
        return index;
    }
}
