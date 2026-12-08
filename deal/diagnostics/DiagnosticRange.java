package deal.diagnostics;

/**
 * A complete immutable half-open UTF-16 source range.
 *
 * <p>Despite their scalar-named fields, offsets and lengths count UTF-16
 * code units in {@code file}. Known offsets satisfy
 * {@code scalarLength == endScalarOffset - startScalarOffset}.
 * {@code endLine}/{@code endColumn} denote the exclusive end. Lines and
 * columns are one-based; columns count UTF-16 units. CRLF consumes two
 * offset units and one line break, a tab one column, and a supplementary
 * character two columns/offset units. These are not JSON UTF-8 byte offsets.</p>
 *
 * <p>This record performs no validation and never throws for any input —
 * including nulls, non-positive positions, and negative or inverted
 * offsets. Defensive normalization of malformed ranges is owned by
 * {@link CompilerDiagnostic} (D9); negative scalar offset components are
 * treated as "no offset information" (UNKNOWN) by that normalization.</p>
 *
 * <p>The origin separates computed source ranges from synthetic anchors:
 * a {@link RangeOrigin#SOURCE} range carries source coordinates and, when
 * available, exact computed UTF-16 offsets, while a {@link RangeOrigin#SYNTHETIC} range uses the canonical
 * zero-length shape {@code (file,1,1,1,1,0,0,0,SYNTHETIC)} and carries an
 * anchor note naming the missing anchor.</p>
 *
 */
public record DiagnosticRange(
    String file,
    int startLine,
    int startColumn,
    int endLine,
    int endColumn,
    int startScalarOffset,
    int endScalarOffset,
    int scalarLength,
    RangeOrigin origin,
    String authoredRevision
) {
    public DiagnosticRange(String file, int startLine, int startColumn, int endLine, int endColumn,
                           int startScalarOffset, int endScalarOffset, int scalarLength, RangeOrigin origin) {
        this(file,startLine,startColumn,endLine,endColumn,startScalarOffset,endScalarOffset,scalarLength,origin,null);
    }

    public DiagnosticRange inAuthoredFragment(String revision) {
        return new DiagnosticRange(file,startLine,startColumn,endLine,endColumn,startScalarOffset,endScalarOffset,
            scalarLength,origin,java.util.Objects.requireNonNull(revision));
    }
    /**
     * The canonical synthetic range
     * {@code (file,1,1,1,1,0,0,0,SYNTHETIC)}: a zero-length range at
     * position (1,1) with equal known offsets. A {@code null} file becomes
     * the empty string (no path known). Never throws.
     */
    public static DiagnosticRange synthetic(String file) {
        return new DiagnosticRange(file == null ? "" : file,
            1, 1, 1, 1, 0, 0, 0, RangeOrigin.SYNTHETIC);
    }

    /**
     * Returns true iff both scalar offset components are non-negative,
     * i.e. the range carries actual computed scalar offset information.
     */
    public boolean hasScalarOffsets() {
        return startScalarOffset >= 0 && endScalarOffset >= 0;
    }

    /**
     * Returns true iff this range is the canonical synthetic shape
     * {@code (file,1,1,1,1,0,0,0,SYNTHETIC)}: positions (1,1)-(1,1),
     * offsets (0,0), zero scalar length, SYNTHETIC origin.
     */
    public boolean isCanonicalSynthetic() {
        return origin == RangeOrigin.SYNTHETIC
            && startLine == 1 && startColumn == 1
            && endLine == 1 && endColumn == 1
            && startScalarOffset == 0 && endScalarOffset == 0
            && scalarLength == 0;
    }
}
