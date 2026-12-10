package deal.amend;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/** Compare persistent forks and differences with ordinary independent maps. */
public final class EffectStateMapTest {
    private record Key(int id,int hash) {
        @Override public int hashCode(){return hash;}
    }
    private record Delta(Integer before,Integer after) {}

    public static void run(){
        var random=new Random(71);
        var keys=new Key[256];
        for(int i=0;i<keys.length;i++)keys[i]=new Key(i,switch(i%5){
            case 0 -> 0;
            case 1 -> Integer.MIN_VALUE;
            case 2 -> Integer.MAX_VALUE;
            case 3 -> i;
            default -> random.nextInt();
        });
        var base=new EffectStateMap<Key,Integer>();
        var facts=new HashMap<Key,Integer>();
        for(int i=0;i<keys.length/2;i++){
            base=base.put(keys[i],i);
            facts.put(keys[i],i);
        }
        for(int trial=0;trial<80;trial++){
            var left=base;var right=trial%2==0?base:new EffectStateMap<Key,Integer>();
            var expectedLeft=new HashMap<>(facts);
            var expectedRight=trial%2==0?new HashMap<>(facts):new HashMap<Key,Integer>();
            for(int edit=0;edit<64;edit++){
                Key key=keys[random.nextInt(keys.length)];int value=random.nextInt(20);
                if(random.nextBoolean()){left=left.put(key,value);expectedLeft.put(key,value);}
                else {right=right.put(key,value);expectedRight.put(key,value);}
            }
            check(base,facts,keys);check(left,expectedLeft,keys);check(right,expectedRight,keys);
            var changes=new HashMap<Key,Delta>();
            left.differences(right,(key,before,after)->{
                if(changes.put(key,new Delta(before,after))!=null)throw new AssertionError("Duplicate difference");
            });
            var expected=new HashMap<Key,Delta>();
            for(Key key:keys){
                var before=expectedLeft.get(key);var after=expectedRight.get(key);
                if(!java.util.Objects.equals(before,after))expected.put(key,new Delta(before,after));
            }
            if(!changes.equals(expected))throw new AssertionError("Incorrect differences across forks");
            var rebuilt=new EffectStateMap<Key,Integer>();
            for(int i=keys.length-1;i>=0;i--)if(expectedLeft.containsKey(keys[i]))rebuilt=rebuilt.put(keys[i],expectedLeft.get(keys[i]));
            if(!left.sameFacts(rebuilt)||left.sameFacts(right)!=expected.isEmpty())throw new AssertionError("Incorrect fixed-point equality");
        }
        // A fork changing one key must not compare the values of unrelated shared facts.
        var shared=new EffectStateMap<Integer,Uncompared>();
        for(int i=0;i<512;i++)shared=shared.put(i,new Uncompared());
        var fork=shared.put(-1,new Uncompared());
        int[] changes={0};
        shared.differences(fork,(key,before,after)->{
            if(key!=-1||before!=null||after==null)throw new AssertionError("Unrelated shared fact visited");
            changes[0]++;
        });
        if(changes[0]!=1)throw new AssertionError("Missing fork addition");
    }

    private static void check(EffectStateMap<Key,Integer> actual,Map<Key,Integer> expected,Key[] keys){
        var visited=new HashMap<Key,Integer>();
        actual.forEach((key,value)->{
            if(visited.put(key,value)!=null)throw new AssertionError("Duplicate key");
        });
        if(!visited.equals(expected))throw new AssertionError("Fork changed existing facts");
        for(Key key:keys)if(!java.util.Objects.equals(actual.get(key),expected.get(key)))throw new AssertionError("Incorrect lookup");
    }

    private static final class Uncompared {
        @Override public boolean equals(Object other){
            if(other!=null)throw new AssertionError("Shared fact compared");
            return false;
        }
        @Override public int hashCode(){return 0;}
    }
}
