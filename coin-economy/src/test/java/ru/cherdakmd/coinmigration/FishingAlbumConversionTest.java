package ru.cherdakmd.coinmigration;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import ru.cherdakmd.chrdkfishing.AlbumRewardJournal;
import static ru.cherdakmd.coinmigration.FishingAlbumConversion.*;

public final class FishingAlbumConversionTest {
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static void denied(Runnable action) {
        try { action.run(); } catch (IllegalArgumentException | ArithmeticException | NullPointerException expected) { return; }
        throw new AssertionError("expected refusal");
    }
    private static Legacy input(UUID line, Map<UUID, Progress> progress, Map<UUID, Map<String, Long>> receipts) {
        return new Legacy("fishing-album",line,line,true,true,progress,receipts);
    }
    public static void main(String[] args) {
        UUID line=UUID.randomUUID(), a=UUID.randomUUID(), b=UUID.randomUUID(), c=UUID.randomUUID();
        var progress=new HashMap<UUID,Progress>();
        progress.put(a,new Progress(3,3,350,350)); progress.put(b,new Progress(1,1,50,50)); progress.put(c,new Progress(0,0,0,0));
        var ar=new HashMap<String,Long>(); ar.put(a.toString(),350L);
        var raw=new HashMap<UUID,Map<String,Long>>(); raw.put(a,ar); raw.put(b,Map.of(b.toString(),50L));
        var old=input(line,progress,raw); progress.clear(); raw.clear(); ar.clear();
        var result=preview(old);
        check(result.source().equals("fishing-album") && result.epoch().equals("coins-v1") && result.lineage().equals(line), "identity");
        check(result.progress().get(a).equals(new Progress(3,3,35000,35000)), "stage three converted");
        check(result.progress().get(b).confirmed()==5000 && result.bankReceipts().get(b).get(b.toString())==5000, "stage one receipt converted");
        check(!result.bankReceipts().containsKey(c) && result.progress().get(c).confirmed()==0, "empty owner remains unpaid");
        for (int stage=0; stage<=4; stage++) {
            // Fail if the actual branch's legacy schedule changes.
            check(result.scheduleMinor().get(stage)==AlbumRewardJournal.cumulativeFor(stage)*100L, "source schedule");
        }
        check(result.scheduleMinor().get(4)-result.progress().get(a).confirmed()==50000, "only future cumulative delta, no replay");
        denied(()->preview(new Legacy("other",line,line,true,true,Map.of(),Map.of())));
        denied(()->preview(new Legacy("fishing-album",line,UUID.randomUUID(),true,true,Map.of(),Map.of())));
        denied(()->preview(new Legacy("fishing-album",line,line,false,true,Map.of(),Map.of())));
        denied(()->preview(new Legacy("fishing-album",line,line,true,false,Map.of(),Map.of())));
        denied(()->preview(input(line,Map.of(a,new Progress(1,2,50,150)),Map.of(a,Map.of(a.toString(),50L)))));
        denied(()->preview(input(line,Map.of(a,new Progress(1,2,50,150)),Map.of(a,Map.of(a.toString(),150L)))));
        denied(()->preview(input(line,Map.of(a,new Progress(1,1,51,51)),Map.of(a,Map.of(a.toString(),51L)))));
        denied(()->preview(input(line,Map.of(a,new Progress(-1,-1,0,0)),Map.of())));
        denied(()->preview(input(line,Map.of(a,new Progress(5,5,850,850)),Map.of(a,Map.of(a.toString(),850L)))));
        denied(()->preview(input(line,Map.of(a,new Progress(1,1,50,50)),Map.of())));
        denied(()->preview(input(line,Map.of(a,new Progress(1,1,50,50)),Map.of(a,Map.of(a.toString(),49L)))));
        denied(()->preview(input(line,Map.of(a,new Progress(1,1,50,50)),Map.of(a,Map.of(b.toString(),50L)))));
        denied(()->preview(input(line,Map.of(a,new Progress(1,1,50,50)),Map.of(a,Map.of(a.toString(),50L,"extra",1L)))));
        denied(()->preview(input(line,Map.of(),Map.of(a,Map.of(a.toString(),50L)))));
        denied(()->preview(input(line,Map.of(a,new Progress(0,0,0,0)),Map.of(a,Map.of(a.toString(),0L)))));
        try { result.bankReceipts().get(a).clear(); throw new AssertionError("mutable output"); } catch (UnsupportedOperationException expected) { }
        Random random=new Random(7402);
        for (int i=0;i<5000;i++) {
            int stage=random.nextInt(5); long value=AlbumRewardJournal.cumulativeFor(stage);
            var p=preview(input(line,Map.of(a,new Progress(stage,stage,value,value)),
                    stage==0 ? Map.of() : Map.of(a,Map.of(a.toString(),value))));
            check(p.progress().get(a).confirmed()==value*100 && p.scheduleMinor().get(stage)==value*100, "random exact totals");
            check((stage==0 && p.bankReceipts().isEmpty()) || p.bankReceipts().get(a).get(a.toString())==value*100, "random receipt");
        }
        System.out.println("Fishing album preview: original schedule, settled receipts, refused uncertainty and 5000 cases OK");
    }
}
