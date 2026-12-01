package ru.cherdakmd.chrdkweb;

import java.nio.file.Path;
import java.util.UUID;

/** Executed against the checked-in Web 0.3.3 JAR only, in disposable directories. */
public final class LegacyWebFixture {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException();
        var identity=new CommunityStore.Identity(UUID.randomUUID(),"Alice");
        try (var store=new CommunityStore(Path.of(args[0]))) {
            String topic=store.createTopic(identity,"Synthetic deleted topic","Synthetic data only");
            store.deleteTopic(new CommunityStore.Actor(identity,false),topic);
        }
        try (var store=new CommunityStore(Path.of(args[1]))) {
            store.createTopic(identity,"Synthetic legacy topic","Synthetic data only");
            store.addFeedback(identity,"Synthetic private legacy appeal");
        }
    }
}
