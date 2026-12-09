package deal.amend;

import deal.diagnostics.DiagnosticCode;
import deal.diagnostics.DiagnosticClassification;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/** Registered diagnostics still require an exact repair scope or obligation. */
public final class RepairDiagnosticRegistry {
    private static final Set<String> PROTOCOL = Set.of("CP1001", "CP1002", "CP1003", "CP1004", "CP1005", "CP1006", "CP1007",
            "CP1010", "CP1011", "CP1012", "CP1013", "CP1020", "CP1021", "CP1022", "CP1023",
            "CP1024", "CP1025", "CP1026", "CP1027", "CP1028", "CP1029", "CP1030");
    private static final RepairDiagnosticRegistry CORE = coreRegistry();
    private final Set<String> codes;

    private RepairDiagnosticRegistry(Set<String> codes) { this.codes = Set.copyOf(codes); }

    private static RepairDiagnosticRegistry coreRegistry() {
        var codes = new HashSet<>(PROTOCOL);
        for (DiagnosticCode code : DiagnosticCode.values()) codes.add(code.code());
        return new RepairDiagnosticRegistry(codes);
    }

    public static RepairDiagnosticRegistry core() { return CORE; }

    public RepairDiagnosticRegistry extend(Collection<String> additional) {
        var result = new HashSet<>(codes);
        result.addAll(additional);
        return new RepairDiagnosticRegistry(result);
    }

    /** Extension registration does not classify diagnostics. */
    public static DiagnosticClassification coreClassification(String code) {
        var language = DiagnosticClassification.forCode(code);
        if (language != null) return language;
        return PROTOCOL.contains(code) ? new DiagnosticClassification(DiagnosticCode.Phase.AMENDMENT_PROTOCOL,
                DiagnosticClassification.Category.PROTOCOL, DiagnosticClassification.Responsibility.PROTOCOL_CONTRACT) : null;
    }

    public boolean contains(String code) { return codes.contains(code); }
}
