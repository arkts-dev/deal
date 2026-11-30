package deal.amend;
public sealed interface PathStep {
    record Field(BindingRef declaration) implements PathStep {}
    record Key(String value) implements PathStep {}
    record Element() implements PathStep {}
}
