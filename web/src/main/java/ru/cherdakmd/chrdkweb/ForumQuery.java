package ru.cherdakmd.chrdkweb;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Bounded, strict query parsing for the public read-only forum. */
record ForumQuery(String search, CommunityStore.Category category, Sort sort, int page) {
    enum Sort { RECENT, OLDEST, REPLIES }
    static final int PAGE_SIZE=10;
    ForumQuery {
        if (search == null || search.length() > 120 || search.codePoints().anyMatch(Character::isISOControl)
                || sort == null || page < 1 || page > 200) throw new IllegalArgumentException("Invalid forum query");
    }
    static ForumQuery parse(String raw) {
        if (raw == null || raw.length() > 1200) throw new IllegalArgumentException("Invalid query");
        Map<String,String> params=new HashMap<>();
        if (!raw.isEmpty()) for (String pair : raw.split("&",-1)) {
            int equals=pair.indexOf('=');
            if (equals < 1) throw new IllegalArgumentException("Malformed parameter");
            String key=pair.substring(0,equals);
            if (!key.equals("q") && !key.equals("category") && !key.equals("sort") && !key.equals("page"))
                throw new IllegalArgumentException("Unknown parameter");
            if (params.putIfAbsent(key,decode(pair.substring(equals+1))) != null) throw new IllegalArgumentException("Repeated parameter");
        }
        String search=params.getOrDefault("q","");
        if (search.length() > 120 || search.codePoints().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("Invalid search");
        search=search.trim();
        String category=params.getOrDefault("category","");
        CommunityStore.Category parsedCategory = category.isEmpty() ? null : CommunityStore.Category.valueOf(category);
        Sort sort = switch (params.getOrDefault("sort","recent")) {
            case "recent" -> Sort.RECENT;
            case "oldest" -> Sort.OLDEST;
            case "replies" -> Sort.REPLIES;
            default -> throw new IllegalArgumentException("Invalid sort");
        };
        String page=params.getOrDefault("page","1");
        if (!page.matches("[1-9][0-9]{0,2}")) throw new IllegalArgumentException("Invalid page");
        return new ForumQuery(search,parsedCategory,sort,Integer.parseInt(page));
    }
    private static String decode(String raw) {
        var bytes=new ByteArrayOutputStream();
        for (int i=0;i<raw.length();i++) {
            char c=raw.charAt(i);
            if (c=='%') {
                if (i+2>=raw.length()) throw new IllegalArgumentException("Invalid escape");
                int a=Character.digit(raw.charAt(++i),16), b=Character.digit(raw.charAt(++i),16);
                if (a<0 || b<0) throw new IllegalArgumentException("Invalid escape");
                bytes.write(a*16+b);
            } else if (c=='+') bytes.write(' ');
            else if (c>=0x21 && c<=0x7e && c!='#') bytes.write(c);
            else throw new IllegalArgumentException("Invalid query character");
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
        } catch (java.nio.charset.CharacterCodingException e) { throw new IllegalArgumentException("Invalid UTF-8",e); }
    }
}
