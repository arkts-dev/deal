package deal.checker;

import deal.ast.*;
import java.util.*;

/** Producer-owned occurrence facts; identity keys distinguish structurally equal syntax. */
public record CheckedSelections(Map<CallExpr,IntrinsicOperation> intrinsics,
                                Map<MemberAccessExpr,Object> members,
                                Map<TypeNode,Symbol> types,
                                Map<QualifiedType,Symbol.ModuleSymbol> namespaces,
                                Map<TypeNode,deal.types.Type> annotations,
                                Map<CallExpr,Object> callees,
                                Map<Object,Symbol> declarations,
                                Set<Object> invalid) {
    public static final CheckedSelections EMPTY = new CheckedSelections(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Set.of());

    public CheckedSelections(Map<CallExpr,IntrinsicOperation> intrinsics, Map<MemberAccessExpr,Object> members,
            Map<TypeNode,Symbol> types, Map<QualifiedType,Symbol.ModuleSymbol> namespaces,
            Map<TypeNode,deal.types.Type> annotations, Map<CallExpr,Object> callees, Map<Object,Symbol> declarations) {
        this(intrinsics,members,types,namespaces,annotations,callees,declarations,Set.of());
    }
    public CheckedSelections {
        intrinsics = freeze(intrinsics); members = freeze(members);
        types = freeze(types); namespaces = freeze(namespaces); annotations = freeze(annotations); callees = freeze(callees); declarations = freeze(declarations);
        var identity = Collections.newSetFromMap(new IdentityHashMap<Object,Boolean>());
        identity.addAll(invalid);
        invalid = Collections.unmodifiableSet(identity);
    }
    private static <K,V> Map<K,V> freeze(Map<K,V> source) {
        return Collections.unmodifiableMap(new IdentityHashMap<>(source));
    }
}
