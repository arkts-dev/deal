package deal.amend;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;

/** An immutable hash trie. Forks share their facts, and joins visit only differing subtrees. */
final class EffectStateMap<K,V> {
    private sealed interface Node<K,V> permits Leaf, Fork {
        int prefix();
    }
    private record Leaf<K,V>(int prefix, Map<K,V> entries) implements Node<K,V> {}
    private record Fork<K,V>(int prefix, int bit, Node<K,V> left, Node<K,V> right) implements Node<K,V> {}

    private final Node<K,V> root;

    EffectStateMap() { this(null); }
    private EffectStateMap(Node<K,V> root) { this.root=root; }

    V get(K key) {
        int hash=key.hashCode();
        Node<K,V> node=root;
        while(node instanceof Fork<K,V> fork) {
            if(prefix(hash,fork.bit)!=fork.prefix)return null;
            node=(hash&fork.bit)==0?fork.left:fork.right;
        }
        return node instanceof Leaf<K,V> leaf&&hash==leaf.prefix?leaf.entries.get(key):null;
    }

    V getOrDefault(K key,V fallback) {
        V value=get(key);
        return value==null?fallback:value;
    }

    EffectStateMap<K,V> put(K key,V value) {
        Node<K,V> next=put(root,key.hashCode(),key,Objects.requireNonNull(value));
        return next==root?this:new EffectStateMap<>(next);
    }

    void forEach(BiConsumer<K,V> consumer) { visit(root,consumer); }

    boolean anyMatch(BiPredicate<K,V> predicate) { return anyMatch(root,predicate); }

    private static <K,V> boolean anyMatch(Node<K,V> node,BiPredicate<K,V> predicate) {
        return switch(node) {
            case null -> false;
            case Leaf<K,V> leaf -> leaf.entries.entrySet().stream().anyMatch(e->predicate.test(e.getKey(),e.getValue()));
            case Fork<K,V> fork -> anyMatch(fork.left,predicate)||anyMatch(fork.right,predicate);
        };
    }

    @FunctionalInterface
    interface Difference<K,V> { void accept(K key,V left,V right); }

    void differences(EffectStateMap<K,V> other,Difference<K,V> consumer) {
        differences(root,other.root,consumer);
    }

    boolean sameFacts(EffectStateMap<K,V> other) { return Objects.equals(root,other.root); }

    // Forks branch on the highest differing hash bit; prefix keeps only higher bits.
    private static int prefix(int hash,int bit) { return hash&~(bit|(bit-1)); }

    private static <K,V> Node<K,V> put(Node<K,V> node,int hash,K key,V value) {
        if(node==null)return new Leaf<>(hash,Map.of(key,value));
        if(node instanceof Leaf<K,V> leaf&&hash==leaf.prefix) {
            if(value.equals(leaf.entries.get(key)))return leaf;
            var entries=new HashMap<>(leaf.entries);
            entries.put(key,value);
            return new Leaf<>(hash,Map.copyOf(entries));
        }
        if(node instanceof Fork<K,V> fork&&prefix(hash,fork.bit)==fork.prefix) {
            if((hash&fork.bit)==0) {
                var left=put(fork.left,hash,key,value);
                return left==fork.left?fork:new Fork<>(fork.prefix,fork.bit,left,fork.right);
            }
            var right=put(fork.right,hash,key,value);
            return right==fork.right?fork:new Fork<>(fork.prefix,fork.bit,fork.left,right);
        }
        int bit=Integer.highestOneBit(hash^node.prefix());
        var entry=new Leaf<>(hash,Map.of(key,value));
        return (hash&bit)==0?new Fork<>(prefix(hash,bit),bit,entry,node):new Fork<>(prefix(hash,bit),bit,node,entry);
    }

    private static <K,V> void visit(Node<K,V> node,BiConsumer<K,V> consumer) {
        switch(node) {
            case null -> { }
            case Leaf<K,V> leaf -> leaf.entries.forEach(consumer);
            case Fork<K,V> fork -> {visit(fork.left,consumer);visit(fork.right,consumer);}
        }
    }

    private static <K,V> void differences(Node<K,V> left,Node<K,V> right,Difference<K,V> consumer) {
        if(left==right)return;
        // Match like prefixes, or descend the broader fork until their ranges align.
        // If neither range contains the other, the keys are disjoint.
        int leftBit=left instanceof Fork<K,V> fork?fork.bit:0;
        int rightBit=right instanceof Fork<K,V> fork?fork.bit:0;
        if(left instanceof Fork<K,V> l&&right instanceof Fork<K,V> r&&leftBit==rightBit&&l.prefix==r.prefix) {
            differences(l.left,r.left,consumer);differences(l.right,r.right,consumer);
        } else if(left instanceof Fork<K,V> l&&right!=null&&Integer.compareUnsigned(leftBit,rightBit)>0&&prefix(right.prefix(),leftBit)==l.prefix) {
            boolean low=(right.prefix()&leftBit)==0;
            differences(l.left,low?right:null,consumer);differences(l.right,low?null:right,consumer);
        } else if(right instanceof Fork<K,V> r&&left!=null&&Integer.compareUnsigned(rightBit,leftBit)>0&&prefix(left.prefix(),rightBit)==r.prefix) {
            boolean low=(left.prefix()&rightBit)==0;
            differences(low?left:null,r.left,consumer);differences(low?null:left,r.right,consumer);
        } else if(left instanceof Leaf<K,V> l&&right instanceof Leaf<K,V> r&&l.prefix==r.prefix) {
            l.entries.forEach((key,value)->{V other=r.entries.get(key);if(!value.equals(other))consumer.accept(key,value,other);});
            r.entries.forEach((key,value)->{if(!l.entries.containsKey(key))consumer.accept(key,null,value);});
        } else {
            visit(left,(key,value)->consumer.accept(key,value,null));
            visit(right,(key,value)->consumer.accept(key,null,value));
        }
    }
}
