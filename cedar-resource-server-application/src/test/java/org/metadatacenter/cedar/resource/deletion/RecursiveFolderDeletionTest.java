package org.metadatacenter.cedar.resource.deletion;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.*;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;
import static org.metadatacenter.cedar.resource.deletion.RecursiveFolderDeletion.*;

class RecursiveFolderDeletionTest {
  private static Entry entry(String id, String type, String parent, int depth) {
    return new Entry(id, id, type, parent, depth, 1, "\"1\"", true, true, false, null);
  }
  private static final Entry ROOT = entry("root", "folder", "home", 0);
  private static final Entry SUB = entry("sub", "folder", "root", 1);
  private static final Entry TEMPLATE = entry("template", "template", "root", 1);
  private static final Entry INSTANCE = entry("instance", "instance", "sub", 2);
  private static final class Fake implements Store {
    Inventory current = new Inventory(List.of(ROOT, SUB, TEMPLATE, INSTANCE), Map.of("template", List.of("instance")));
    List<String> removed = new ArrayList<>();
    String fail;
    final Set<String> reserved = new HashSet<>();
    Map<String, OutsideInstance> readableOutside = Map.of();
    Runnable afterReserve = () -> {};
    public Reservation reserveConstraints(List<String> ids) {
      reserved.addAll(ids);
      afterReserve.run();
      return reserved::clear;
    }
    public Inventory inventory() { return current; }
    @Override public Map<String, OutsideInstance> readableOutsideInstances(Set<String> ids) {
      Map<String, OutsideInstance> out = new HashMap<>();
      for (String id : ids) {
        if (readableOutside.containsKey(id)) out.put(id, readableOutside.get(id));
      }
      return out;
    }
    public Step delete(Entry e) {
      if (e.id().equals(fail)) return new Step(false, Reason.ITEM_CHANGED);
      removed.add(e.id()); return new Step(true, Reason.COMPLETED);
    }
  }
  @Test void internalInstancesAreAllowedAndDeletedBeforeTemplatesAndFolders() throws Exception {
    Fake store = new Fake(); var service = new RecursiveFolderDeletion(store, "user", "root");
    Plan plan = service.plan();
    assertTrue(plan.allowed()); assertEquals(1, plan.templatesWithInstances());
    assertEquals(0, plan.templatesWithOutsideInstances());
    assertEquals(Map.of("folder", 2L, "template", 1L, "element", 0L, "field", 0L, "instance", 1L), plan.counts());
    assertEquals("completed", service.execute(plan.token()).status());
    assertEquals(List.of("instance", "template", "sub", "root"), store.removed);
  }
  @Test void outsideReferencesRefuseTheWholeOperationAndCountAffectedTemplates() throws Exception {
    Fake store = new Fake(); store.current = new Inventory(store.current.entries(), Map.of("template", List.of("instance", "outside", "hidden")));
    var service = new RecursiveFolderDeletion(store, "user", "root"); Plan plan = service.plan();
    assertFalse(plan.allowed()); assertEquals(1, plan.templatesWithOutsideInstances()); assertEquals(2, plan.instancesOutside());
    assertEquals("blocked", service.execute(plan.token()).status()); assertTrue(store.removed.isEmpty());
    assertFalse(plan.items().toString().contains("outside"));
  }
  @Test void unreadableDescendantIsCountedButItsIdentityIsNotExposed() throws Exception {
    Fake store = new Fake();
    var hidden = new Entry("secret", "Private name", "field", "root", 1, 1, "\"1\"", false, false, false, null);
    store.current = new Inventory(List.of(ROOT, hidden), Map.of());
    var service = new RecursiveFolderDeletion(store, "user", "root"); Plan plan = service.plan();
    assertFalse(plan.allowed()); assertEquals(1, plan.restrictedItems());
    Item item = plan.items().stream().filter(i -> i.type().equals("field")).findFirst().orElseThrow();
    assertNull(item.id()); assertNull(item.name());
    assertEquals("blocked", service.execute(plan.token()).status()); assertTrue(store.removed.isEmpty());
  }
  @Test void changedTopologyOrReferencesInvalidateConfirmationEvenWhenCountsAreEqual() throws Exception {
    Fake store = new Fake(); var service = new RecursiveFolderDeletion(store, "user", "root"); String token = service.plan().token();
    store.current = new Inventory(store.current.entries(), Map.of("template", List.of("outside")));
    assertEquals("changed", service.execute(token).status()); assertTrue(store.removed.isEmpty());
    store.current = new Inventory(List.of(ROOT, SUB, TEMPLATE, entry("replacement", "instance", "sub", 2)), Map.of("template", List.of("replacement")));
    assertEquals("changed", service.execute(token).status()); assertTrue(store.removed.isEmpty());
  }
  @Test void changedPermissionAndUserInvalidateConfirmation() throws Exception {
    Fake store = new Fake(); var service = new RecursiveFolderDeletion(store, "user", "root"); String token = service.plan().token();
    assertEquals("changed", new RecursiveFolderDeletion(store, "another", "root").execute(token).status());
    var denied = new Entry(ROOT.id(), ROOT.name(), ROOT.type(), ROOT.parentId(), 0, 1, "\"1\"", true, false, false, null);
    store.current = new Inventory(List.of(denied, SUB, TEMPLATE, INSTANCE), store.current.references());
    assertEquals("changed", service.execute(token).status()); assertTrue(store.removed.isEmpty());
  }
  @Test void stopAfterFailureAndReportCompletedWorkWithoutDeletingParents() throws Exception {
    Fake store = new Fake(); store.fail = "template";
    var service = new RecursiveFolderDeletion(store, "user", "root"); Outcome result = service.execute(service.plan().token());
    assertEquals("stopped", result.status()); assertEquals(1, result.deleted().get("instance")); assertEquals(3, result.remaining());
    assertEquals(List.of("instance"), store.removed);
  }
  @Test void protectedDescendantRefusesTheWholeOperation() throws Exception {
    Fake store = new Fake();
    Entry protectedChild = new Entry("protected", "Protected", "folder", "root", 1, 1, "\"1\"", true, true, true, null);
    store.current = new Inventory(List.of(ROOT, protectedChild), Map.of());
    var service = new RecursiveFolderDeletion(store, "user", "root");
    Plan plan = service.plan();
    assertFalse(plan.allowed()); assertEquals(1, plan.protectedFolders());
    assertEquals("blocked", service.execute(plan.token()).status()); assertTrue(store.removed.isEmpty());
  }
  @Test void graphIterationOrderDoesNotChangeTheConfirmation() throws Exception {
    Fake store = new Fake(); var service = new RecursiveFolderDeletion(store, "user", "root");
    String token = service.plan().token();
    store.current = new Inventory(List.of(INSTANCE, TEMPLATE, SUB, ROOT), store.current.references());
    assertEquals(token, service.plan().token());
  }
  @Test void incompleteReferenceInventoryFailsClosed() {
    Fake store = new Fake(); store.current = new Inventory(store.current.entries(), Map.of());
    assertThrows(IllegalStateException.class, () -> new RecursiveFolderDeletion(store, "user", "root").plan());
    assertTrue(store.removed.isEmpty());
  }
  /**
   * A confirmation repeats its inventory before it deletes anything, and only that repeat fails with
   * IllegalStateException. The same exception from a deletion stops the deletion and is reported in its
   * outcome. The resource server answers the exception as an inventory that could not be completed,
   * which is accurate only because nothing has been deleted by then.
   */
  @Test void anIncompleteInventoryRefusesTheConfirmationBeforeAnythingIsDeleted() throws Exception {
    Fake store = new Fake(); var service = new RecursiveFolderDeletion(store, "user", "root");
    String token = service.plan().token();
    Inventory complete = store.current;
    store.current = new Inventory(complete.entries(), Map.of());
    assertThrows(IllegalStateException.class, () -> service.execute(token));
    assertTrue(store.removed.isEmpty());
    Store failing = new Store() {
      public Inventory inventory() { return complete; }
      public Step delete(Entry entry) { throw new IllegalStateException("The folder path changed while it was being checked"); }
    };
    assertEquals("stopped", new RecursiveFolderDeletion(failing, "user", "root").execute(token).status());
  }
  @Test void aLostDeleteResponseRequiresAReinventoryBeforeRetryingTheSurvivors() throws Exception {
    var remaining = new LinkedHashMap<String,Entry>();
    for (Entry entry : List.of(ROOT,SUB,TEMPLATE,INSTANCE)) remaining.put(entry.id(),entry);
    var attempts = new ArrayList<String>();
    Store store = new Store() {
      public Inventory inventory() {
        return new Inventory(new ArrayList<>(remaining.values()),
            Map.of("template",remaining.containsKey("instance") ? List.of("instance") : List.of()));
      }
      public Step delete(Entry entry) throws Exception {
        attempts.add(entry.id());
        assertNotNull(remaining.remove(entry.id()),"a retry must not repeat a completed delete");
        if (entry.id().equals("instance")) throw new java.io.IOException("connection lost after committing delete");
        return new Step(true,Reason.COMPLETED);
      }
    };
    var service = new RecursiveFolderDeletion(store,"user","root");
    String token = service.plan().token();
    Outcome lost = service.execute(token);
    assertEquals("stopped",lost.status());
    assertEquals(0,lost.deleted().get("instance"),"the unacknowledged delete must not be reported as confirmed");
    assertTrue(remaining.containsKey("root"));
    assertEquals("changed",service.execute(token).status());
    assertEquals(List.of("instance"),attempts);
    assertEquals("completed",service.execute(service.plan().token()).status());
    assertTrue(remaining.isEmpty());
    assertEquals(List.of("instance","template","sub","root"),attempts);
  }

  private static Entry version(String id, int depth, String previous) {
    return new Entry(id, id, "template", "root", depth, 1, "\"1\"", true, true, false, previous);
  }
  private static List<Entry> chain(List<String> ids, String depths) {
    List<Entry> chain = new ArrayList<>();
    String previous = null;
    for (int i = 0; i < ids.size(); i++) {
      int depth = switch (depths) {
        case "equal" -> 1;
        case "oldest-deepest" -> ids.size() - i;
        default -> i + 1;
      };
      chain.add(version(ids.get(i), depth, previous));
      previous = ids.get(i);
    }
    return chain;
  }
  private static void permutations(List<String> prefix, List<String> rest, List<List<String>> out) {
    if (rest.isEmpty()) { out.add(prefix); return; }
    for (String next : rest) {
      List<String> remaining = new ArrayList<>(rest); remaining.remove(next);
      List<String> longer = new ArrayList<>(prefix); longer.add(next);
      permutations(longer, remaining, out);
    }
  }
  /** Chains of two to four versions, oldest first, under every identifier order and three depth patterns. */
  static Stream<Arguments> chains() {
    List<Arguments> cases = new ArrayList<>();
    for (int length = 2; length <= 4; length++) {
      List<List<String>> orders = new ArrayList<>();
      permutations(List.of(), List.of("a", "k", "t", "z").subList(0, length), orders);
      for (List<String> ids : orders)
        for (String depths : List.of("equal", "oldest-deepest", "newest-deepest"))
          cases.add(Arguments.of(ids, depths));
    }
    return cases.stream();
  }
  @ParameterizedTest(name = "versions {0}, depths {1}")
  @MethodSource("chains")
  void aVersionIsDeletedBeforeTheVersionItWasMadeFrom(List<String> ids, String depths) throws Exception {
    Fake store = new Fake();
    List<Entry> entries = new ArrayList<>(List.of(ROOT, SUB));
    entries.addAll(chain(ids, depths));
    Map<String, List<String>> references = new HashMap<>();
    ids.forEach(id -> references.put(id, List.of()));
    store.current = new Inventory(entries, references);
    var service = new RecursiveFolderDeletion(store, "user", "root");
    assertEquals("completed", service.execute(service.plan().token()).status());
    List<String> newestFirst = new ArrayList<>(ids);
    Collections.reverse(newestFirst);
    assertEquals(newestFirst, store.removed.stream().filter(ids::contains).toList());
    assertEquals(List.of("sub", "root"), store.removed.subList(ids.size(), store.removed.size()));
  }
  @Test void aPredecessorOutsideTheFolderDoesNotHoldBackItsSuccessor() throws Exception {
    Fake store = new Fake();
    store.current = new Inventory(List.of(ROOT, version("draft", 1, "elsewhere")), Map.of("draft", List.of()));
    var service = new RecursiveFolderDeletion(store, "user", "root");
    assertEquals("completed", service.execute(service.plan().token()).status());
    assertEquals(List.of("draft", "root"), store.removed);
  }
  // Missing proof must still refuse the whole tree. A complete inventory enables ordered deletion.
  private static final Entry CONSTRAINT = entry("constraint", VALUE_CONSTRAINT, "sub", 2);

  @ParameterizedTest(name = "value constraint at depth {0}")
  @ValueSource(ints = {1, 2, 5})
  void aValueConstraintWithoutReferenceProofRefusesTheWholeTree(int depth) throws Exception {
    Fake store = new Fake();
    Entry constraint = entry("constraint", VALUE_CONSTRAINT, depth == 1 ? "root" : "sub", depth);
    store.current = new Inventory(List.of(ROOT, SUB, TEMPLATE, INSTANCE, constraint), store.current.references());
    var service = new RecursiveFolderDeletion(store, "user", "root");
    Plan plan = service.plan();
    assertFalse(plan.allowed());
    assertEquals(1, plan.restrictedItems());
    assertEquals(0, plan.protectedFolders()); assertEquals(0, plan.templatesWithOutsideInstances());
    Item item = plan.items().stream().filter(i -> i.type().equals(VALUE_CONSTRAINT)).findFirst().orElseThrow();
    assertEquals("constraint", item.id()); assertFalse(item.deletable());
    assertTrue(plan.items().stream().filter(i -> !i.type().equals(VALUE_CONSTRAINT)).allMatch(Item::deletable),
        "the other members stay deletable, so only the value constraint is reported as the blocker");
    Outcome outcome = service.execute(plan.token());
    assertEquals("blocked", outcome.status()); assertEquals(Reason.BLOCKED.code(), outcome.code());
    assertEquals(5, outcome.remaining());
    assertTrue(store.removed.isEmpty(), "the instance, which would go first, must survive too");
    assertTrue(outcome.deleted().values().stream().allMatch(n -> n == 0));
  }
  @Test void insideBindingsOperandsAndVersionEdgesAreRemovedBeforeTheirTargets() throws Exception {
    Fake store = new Fake();
    Entry field = entry("bound", "field", "root", 1);
    Entry operand = entry("operand", VALUE_CONSTRAINT, "root", 1);
    Entry successor = new Entry("successor", "new", VALUE_CONSTRAINT, "root", 1,
        1, "\"1\"", true, true, false, "constraint");
    store.current = new Inventory(List.of(ROOT, SUB, CONSTRAINT, TEMPLATE, INSTANCE, field, operand, successor),
        Map.of("template", List.of("instance"), "constraint", List.of("bound", "template", "successor", "successor"),
            "successor", List.of("operand"), "operand", List.of()));
    var service = new RecursiveFolderDeletion(store, "user", "root");
    Plan plan = service.plan();
    assertTrue(plan.allowed());
    assertEquals("completed", service.execute(plan.token()).status());
    assertEquals(List.of("instance", "bound", "template", "operand", "successor", "constraint", "sub", "root"),
        store.removed);
  }

  @Test void aBindingDuringAcquisitionMakesConfirmationStaleAndReleasesAllReservations() throws Exception {
    Fake store = new Fake();
    var entries = List.of(ROOT, SUB, CONSTRAINT, entry("other", VALUE_CONSTRAINT, "root", 1));
    store.current = new Inventory(entries, Map.of("constraint", List.of(), "other", List.of()));
    var service = new RecursiveFolderDeletion(store, "user", "root");
    var safe = service.plan();
    assertTrue(store.reserved.isEmpty());
    store.afterReserve = () -> {
      assertEquals(Set.of("constraint", "other"), store.reserved);
      store.current = new Inventory(entries, Map.of("constraint", List.of(), "other", List.of("outside")));
    };
    assertEquals("changed", service.execute(safe.token()).status());
    assertTrue(store.removed.isEmpty());
    assertTrue(store.reserved.isEmpty());
  }

  @Test void privateOutsideReferencesAndCyclesBlockAndNeverLeak() throws Exception {
    Fake store = new Fake();
    var service = new RecursiveFolderDeletion(store, "user", "root");
    var entries = List.of(ROOT, SUB, CONSTRAINT, entry("second", VALUE_CONSTRAINT, "root", 1));
    store.current = new Inventory(entries, Map.of("constraint", List.of("private-source"), "second", List.of()));
    Plan plan = service.plan();
    assertFalse(plan.allowed());
    assertFalse(plan.toString().contains("private-source"));
    assertEquals("blocked", service.execute(plan.token()).status());
    store.current = new Inventory(entries, Map.of("constraint", List.of("other-private"), "second", List.of()));
    assertEquals("changed", service.execute(plan.token()).status());
    store.current = new Inventory(entries, Map.of("constraint", List.of("second"), "second", List.of("constraint")));
    Plan cycle = service.plan();
    assertFalse(cycle.allowed());
    assertEquals("blocked", service.execute(cycle.token()).status());
    assertTrue(store.removed.isEmpty());
  }

  @Test void aChangedInternalBindingInvalidatesConfirmationEvenWhenBothPlansAreSafe() throws Exception {
    Fake store = new Fake();
    var service = new RecursiveFolderDeletion(store, "user", "root");
    var entries = List.of(ROOT, SUB, CONSTRAINT, entry("a", "field", "root", 1), entry("b", "field", "root", 1));
    store.current = new Inventory(entries, Map.of("constraint", List.of("a")));
    Plan plan = service.plan();
    assertTrue(plan.allowed());
    store.current = new Inventory(entries, Map.of("constraint", List.of("b")));
    assertTrue(service.plan().allowed());
    assertEquals("changed", service.execute(plan.token()).status());
    assertTrue(store.removed.isEmpty());
  }

  @Test void valueConstraintsAreCountedUnderTheirOwnType() throws Exception {
    Fake store = new Fake();
    store.current = new Inventory(List.of(ROOT, SUB, CONSTRAINT, entry("successor", VALUE_CONSTRAINT, "root", 1)), Map.of());
    Plan plan = new RecursiveFolderDeletion(store, "user", "root").plan();
    assertEquals(Map.of("folder", 2L, "template", 0L, "element", 0L, "field", 0L, "instance", 0L,
        VALUE_CONSTRAINT, 2L), plan.counts());
    assertEquals(2, plan.restrictedItems(), "each value constraint is one blocker");
  }
  @Test void aFolderWithoutValueConstraintsKeepsItsLegacyCounts() throws Exception {
    Fake store = new Fake(); var service = new RecursiveFolderDeletion(store, "user", "root");
    Plan plan = service.plan();
    assertEquals(List.of("folder", "template", "element", "field", "instance"), List.copyOf(plan.counts().keySet()));
    Outcome outcome = service.execute(plan.token());
    assertEquals(List.of("folder", "template", "element", "field", "instance"), List.copyOf(outcome.deleted().keySet()));
  }
  @ParameterizedTest(name = "caller may delete it: {0}")
  @ValueSource(booleans = {true, false})
  void aHiddenValueConstraintBlocksOnceWithoutRevealingItsIdentity(boolean deletable) throws Exception {
    Fake store = new Fake();
    var hidden = new Entry("private-constraint", "Private constraint", VALUE_CONSTRAINT, "sub", 2, 1, "\"1\"",
        false, deletable, false, null);
    store.current = new Inventory(List.of(ROOT, SUB, hidden), Map.of());
    var service = new RecursiveFolderDeletion(store, "user", "root");
    Plan plan = service.plan();
    assertFalse(plan.allowed()); assertEquals(1, plan.restrictedItems());
    Item item = plan.items().stream().filter(i -> i.type().equals(VALUE_CONSTRAINT)).findFirst().orElseThrow();
    assertNull(item.id()); assertNull(item.name()); assertNull(item.parentId());
    assertEquals(0, item.instancesInside()); assertEquals(0, item.instancesOutside());
    assertFalse(plan.toString().contains("private-constraint")); assertFalse(plan.toString().contains("Private constraint"));
    assertEquals("blocked", service.execute(plan.token()).status()); assertTrue(store.removed.isEmpty());
  }
  @Test void aValueConstraintAddedAfterConfirmationIsRefusedAndThenBlocks() throws Exception {
    Fake store = new Fake(); var service = new RecursiveFolderDeletion(store, "user", "root");
    String token = service.plan().token();
    store.current = new Inventory(List.of(ROOT, SUB, TEMPLATE, INSTANCE, CONSTRAINT), store.current.references());
    assertEquals("changed", service.execute(token).status()); assertTrue(store.removed.isEmpty());
    assertEquals("blocked", service.execute(service.plan().token()).status()); assertTrue(store.removed.isEmpty());
  }
  /** Experimental spellings of the type, and any other unknown type, make the inventory inconsistent. */
  @ParameterizedTest(name = "type {0}")
  @ValueSource(strings = {"value-domain", "valueDomain", "ValueConstraint", "value-constraints", ""})
  void anUnrecognizedTypeFailsClosed(String type) {
    Fake store = new Fake();
    store.current = new Inventory(List.of(ROOT, entry("unknown", type, "root", 1)), Map.of());
    assertThrows(IllegalStateException.class, () -> new RecursiveFolderDeletion(store, "user", "root").plan());
    assertTrue(store.removed.isEmpty());
  }
  @Test void aCyclicVersionChainStillOrdersAndDeletesEverything() throws Exception {
    Fake store = new Fake();
    store.current = new Inventory(List.of(ROOT, version("one", 1, "two"), version("two", 1, "one")),
        Map.of("one", List.of(), "two", List.of()));
    var service = new RecursiveFolderDeletion(store, "user", "root");
    assertEquals("completed", service.execute(service.plan().token()).status());
    assertEquals(Set.of("one", "two", "root"), Set.copyOf(store.removed));
  }
  @Test void outsideInstancesSeparateReadableAndRestrictedWithoutDisclosingUnreadable() throws Exception {
    Fake store = new Fake();
    store.current = new Inventory(store.current.entries(),
        Map.of("template", List.of("instance", "ext-b", "ext-a", "secret-inst")));
    store.readableOutside = Map.of(
        "ext-b", new OutsideInstance("ext-b", "Zeta metadata", "folder-1", "Shared folder"),
        "ext-a", new OutsideInstance("ext-a", "Alpha metadata", null, "Must be cleared"));
    Plan plan = new RecursiveFolderDeletion(store, "user", "root").plan();
    assertFalse(plan.allowed());
    assertEquals(3, plan.instancesOutside());
    assertEquals(1, plan.instancesOutsideRestricted());
    Item tpl = plan.items().stream().filter(i -> "template".equals(i.id())).findFirst().orElseThrow();
    assertEquals(1, tpl.instancesInside());
    assertEquals(3, tpl.instancesOutside());
    assertEquals(1, tpl.instancesOutsideRestricted());
    assertEquals(List.of(
        new OutsideInstance("ext-a", "Alpha metadata", null, null),
        new OutsideInstance("ext-b", "Zeta metadata", "folder-1", "Shared folder")),
        tpl.accessibleOutsideInstances());
    assertFalse(plan.toString().contains("secret-inst"));
    assertFalse(plan.toString().contains("Must be cleared"));
  }
  @Test void unreadableTemplateNeverDisclosesOutsideInstances() throws Exception {
    Fake store = new Fake();
    var hiddenTemplate = new Entry("hidden-tpl", "Secret template", "template", "root", 1, 1, "\"1\"",
        false, false, false, null);
    store.current = new Inventory(List.of(ROOT, hiddenTemplate), Map.of("hidden-tpl", List.of("ext-1")));
    store.readableOutside = Map.of("ext-1", new OutsideInstance("ext-1", "Visible elsewhere", "f1", "Folder"));
    Plan plan = new RecursiveFolderDeletion(store, "user", "root").plan();
    assertFalse(plan.allowed());
    assertEquals(1, plan.instancesOutside());
    assertEquals(1, plan.instancesOutsideRestricted());
    Item tpl = plan.items().stream().filter(i -> "template".equals(i.type())).findFirst().orElseThrow();
    assertNull(tpl.id());
    assertEquals(1, tpl.instancesOutside());
    assertEquals(1, tpl.instancesOutsideRestricted());
    assertTrue(tpl.accessibleOutsideInstances().isEmpty());
    assertFalse(plan.toString().contains("ext-1"));
  }
  @Test void readableOutsideInstancesAreCappedWhileTotalAndRestrictedCountsStayExact() throws Exception {
    Fake store = new Fake();
    List<String> refs = new ArrayList<>();
    Map<String, OutsideInstance> readable = new HashMap<>();
    int total = MAX_OUTSIDE_INSTANCES + 5;
    for (int i = 0; i < total; i++) {
      String id = String.format("ext-%03d", i);
      refs.add(id);
      readable.put(id, new OutsideInstance(id, "Record " + id, "other", "Other"));
    }
    refs.add("private-one");
    store.current = new Inventory(List.of(ROOT, TEMPLATE), Map.of("template", refs));
    store.readableOutside = readable;
    Plan plan = new RecursiveFolderDeletion(store, "user", "root").plan();
    assertFalse(plan.allowed());
    assertEquals(total + 1, plan.instancesOutside());
    assertEquals(1, plan.instancesOutsideRestricted());
    Item tpl = plan.items().stream().filter(i -> "template".equals(i.id())).findFirst().orElseThrow();
    assertEquals(MAX_OUTSIDE_INSTANCES, tpl.accessibleOutsideInstances().size());
    assertEquals("ext-000", tpl.accessibleOutsideInstances().get(0).id());
    assertFalse(plan.toString().contains("private-one"));
  }
}
