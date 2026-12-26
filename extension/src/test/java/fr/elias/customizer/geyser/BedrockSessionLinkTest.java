package fr.elias.customizer.geyser;

import fr.elias.customiZer.api.bedrock.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.junit.Test;
import static org.junit.Assert.*;

public class BedrockSessionLinkTest {
    private void until(BooleanSupplier ready) throws Exception {
        for(int i=0;i<200 && !ready.getAsBoolean();i++) Thread.sleep(15);
        assertTrue(ready.getAsBoolean());
    }
    @Test public void routesTwoBackendsAndMovesProfiles() throws Exception {
        String key = UUID.randomUUID().toString();
        String u = UUID.randomUUID().toString(), v = UUID.randomUUID().toString();
        String mob = UUID.randomUUID().toString();
        var clients = Map.of(u,"one",v,"two");
        var changes = new LinkedBlockingQueue<String>();
        var bridge = new EntityBridge.Geyser() {
            public String getVersion(){return "test";}
            public String[] getRegistered(){return new String[0];}
            public void changed(String id,int number,String[] viewers){changes.add(number+":"+String.join("",viewers));}
        };
        try(var a=new SessionLink(key,s->{},true);var b=new SessionLink(key,s->{},true);
            var first=new SessionLink(key,s->{},true);var second=new SessionLink(key,s->{},true)) {
            first.members(Set.of(u)); second.members(Set.of(v));
            first.connect(a.listen(0,bridge,()->clients));
            second.connect(b.listen(0,bridge,()->clients));
            until(()->first.textProfile(u).equals("one") && second.textProfile(v).equals("two"));
            assertEquals("",first.textProfile(v));
            assertEquals("",second.textProfile(u));
            first.put(mob,12,new String[]{"fox","fox","idle","0","rev"});
            assertEquals("12:"+u,changes.poll(2,TimeUnit.SECONDS));
            first.members(Set.of()); second.members(Set.of(u,v));
            until(()->first.textProfile(u).isEmpty() && second.textProfile(u).equals("one"));
            assertFalse(a.serves(u)); assertTrue(b.serves(u));
        }
    }

    @Test public void exchangesSessionsAndClearsDepartedPlayers() throws Exception {
        String key=UUID.randomUUID().toString();
        var clients=new ConcurrentHashMap<String,String>();
        String player=UUID.randomUUID().toString(), mob=UUID.randomUUID().toString();
        clients.put(player,"hud.hp=61000");
        var changes=new LinkedBlockingQueue<String>();
        try(var proxy=new SessionLink(key,s->{ }); var backend=new SessionLink(key,s->{ })) {
            int port=proxy.listen(0,new EntityBridge.Geyser(){
                public String getVersion(){return "test";}
                public String[] getRegistered(){return new String[]{"fox=rev"};}
                public void changed(String id,int number,String[] viewers){changes.add(id+":"+number+":"+String.join("",viewers));}
            },()->Map.copyOf(clients));
            backend.connect(port);
            backend.put(mob,12,new String[]{"fox","fox","idle","0","rev"});
            until(()->backend.textProfile(player).equals("hud.hp=61000"));
            assertEquals(mob+":12:"+player,changes.poll(2,TimeUnit.SECONDS));
            assertEquals("idle",proxy.lookup(mob)[2]);
            assertArrayEquals(new String[]{"fox=rev"},backend.getRegistered());
            clients.clear(); backend.remove(mob);
            until(()->backend.textProfile(player).isEmpty() && proxy.lookup(mob).length==0);
        }
    }
}
