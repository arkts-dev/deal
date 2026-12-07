package deal.amend;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Shared graph mechanics; callers own dependency discovery and repair policy. */
public final class RepairDependencyGraph {
    private RepairDependencyGraph() {}

    /** Vertices are list indexes; edges name valid indexes. Retains caller iteration order. */
    public static SccResult stronglyConnectedComponents(List<Set<Integer>> dependencies) {
        int size = dependencies.size();
        int[] index = new int[size];
        int[] low = new int[size];
        int[] groupByNode = new int[size];
        boolean[] onStack = new boolean[size];
        java.util.Arrays.fill(index, -1);
        java.util.Arrays.fill(groupByNode, -1);
        java.util.ArrayDeque<Integer> stack = new java.util.ArrayDeque<>();
        int[] nextIndex = {0};
        int[] nextGroup = {0};
        for (int node = 0; node < size; node++) {
            if (index[node] < 0) strongConnect(
                    node, dependencies, index, low, groupByNode, onStack, stack, nextIndex, nextGroup);
        }
        List<Set<Integer>> groupDependencies = new ArrayList<>();
        for (int group = 0; group < nextGroup[0]; group++) groupDependencies.add(new LinkedHashSet<>());
        for (int node = 0; node < size; node++) {
            for (int dependency : dependencies.get(node)) {
                int from = groupByNode[node];
                int to = groupByNode[dependency];
                if (from != to) groupDependencies.get(from).add(to);
            }
        }
        return new SccResult(groupByNode, groupDependencies);
    }

    private static void strongConnect(
            int node,
            List<Set<Integer>> dependencies,
            int[] index,
            int[] low,
            int[] groupByNode,
            boolean[] onStack,
            java.util.ArrayDeque<Integer> stack,
            int[] nextIndex,
            int[] nextGroup) {
        index[node] = nextIndex[0];
        low[node] = nextIndex[0]++;
        stack.push(node);
        onStack[node] = true;
        for (int dependency : dependencies.get(node)) {
            if (index[dependency] < 0) {
                strongConnect(dependency, dependencies, index, low, groupByNode,
                        onStack, stack, nextIndex, nextGroup);
                low[node] = Math.min(low[node], low[dependency]);
            } else if (onStack[dependency]) {
                low[node] = Math.min(low[node], index[dependency]);
            }
        }
        if (low[node] != index[node]) return;
        while (true) {
            int member = stack.pop();
            onStack[member] = false;
            groupByNode[member] = nextGroup[0];
            if (member == node) break;
        }
        nextGroup[0]++;
    }

    /** Reflexive/transitive reachability in the condensed group graph. */
    public static boolean groupDependsOn(
            int group,
            int target,
            List<Set<Integer>> dependencies) {
        if (group == target) return true;
        Set<Integer> visited = new LinkedHashSet<>();
        java.util.ArrayDeque<Integer> pending = new java.util.ArrayDeque<>(dependencies.get(group));
        while (!pending.isEmpty()) {
            int current = pending.removeFirst();
            if (!visited.add(current)) continue;
            if (current == target) return true;
            pending.addAll(dependencies.get(current));
        }
        return false;
    }

    /** Fresh mutable graph result, owned by the caller. */
    public record SccResult(int[] groupByNode, List<Set<Integer>> groupDependencies) {}
}
