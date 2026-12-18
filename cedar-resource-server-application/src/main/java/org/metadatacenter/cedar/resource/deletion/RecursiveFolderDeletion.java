package org.metadatacenter.cedar.resource.deletion;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.metadatacenter.util.json.JsonMapper;
import org.jspecify.annotations.Nullable;

/**
 * A fixed, optimistic deletion plan. Inventory is unfiltered; the public projection redacts unreadable
 * names/identifiers. A changed confirmation deletes nothing. Execution stops at the first failure and
 * reports partial progress: multiple databases cannot provide an atomic recursive delete. A member whose
 * safety cannot be established for the whole tree before deletion begins
 * blocks the entire plan, so nothing is deleted.
 */
public final class RecursiveFolderDeletion {
  /** Maximum caller-readable outside instances listed inline per template in a deletion plan. */
  public static final int MAX_OUTSIDE_INSTANCES = 50;
  /** A caller-readable instance outside the folder that blocks deleting a template. */
  public record OutsideInstance(
      String id,
      String name,
      @Nullable String parentId,
      @Nullable String parentName) {}
  /** previousVersionId is the version this one was made from, or null when it has none. */
  public record Entry(String id, String name, String type, String parentId, int depth,
                      long graphRevision, String etag, boolean readable, boolean deletable,
                      boolean protectedFolder, @Nullable String previousVersionId) {}
  public record Inventory(List<Entry> entries, Map<String, List<String>> references) {}
  public record Item(@Nullable String id, @Nullable String name, String type, @Nullable String parentId, int depth,
                     boolean deletable, boolean protectedFolder, long instancesInside, long instancesOutside,
                     long instancesOutsideRestricted, List<OutsideInstance> accessibleOutsideInstances) {
    public Item(@Nullable String id, @Nullable String name, String type, @Nullable String parentId, int depth,
                boolean deletable, boolean protectedFolder, long instancesInside, long instancesOutside) {
      this(id, name, type, parentId, depth, deletable, protectedFolder, instancesInside, instancesOutside,
          instancesOutside, List.of());
    }
  }
  public record Plan(String token, boolean allowed, Map<String, Long> counts, List<Item> items,
                     long restrictedItems, long protectedFolders, long templatesWithInstances,
                     long templatesWithOutsideInstances, long instancesOutside,
                     long instancesOutsideRestricted) {}
  /**
   * Stable protocol codes let hosts localise every outcome. A refusal carries the reason's message in
   * the shared error body, which names the refusal by its error key rather than by this code.
   */
  public enum Reason {
    NOT_OWNER("Only the owner of this folder can delete it and its contents."),
    PROTECTED_ROOT("Home and system folders cannot be deleted."),
    INVALID_TOKEN("A current deletion inventory token is required."),
    INVENTORY_UNAVAILABLE("The complete inventory could not be checked. Refresh and try again."),
    CHANGED("The folder changed. Review a new inventory before deleting."),
    BLOCKED("The folder cannot be deleted. Review the blockers."),
    STOPPED("Deletion stopped. Refresh the inventory to check what remains."),
    ITEM_CHANGED("An item changed or its permission changed. Refresh the inventory before continuing."),
    FOLDER_CHANGED("A folder changed or gained new contents. Refresh the inventory before continuing."),
    CLEANUP_PENDING("Artifact cleanup is pending. Refresh the inventory before continuing."),
    ARTIFACT_REFUSED("An artifact could not be deleted. Refresh the inventory to check permissions and template references."),
    COMPLETED("Deletion completed.");
    private final String message;
    Reason(String message) { this.message = message; }
    public String code() { return "FOLDER_DELETE_" + name(); }
    public String message() { return message; }
  }
  public record Step(boolean completed, Reason reason) {}
  public record Outcome(String status, Map<String, Long> deleted, long remaining, String message, String code) {
    public Outcome(String status, Map<String, Long> deleted, long remaining, Reason reason) {
      this(status, deleted, remaining, reason.message(), reason.code());
    }
  }
  @FunctionalInterface
  public interface Reservation extends AutoCloseable {
    @Override void close();
  }
  public interface Store {
    /** Hold off new bindings to every target until the confirmed operation ends. */
    default Reservation reserveConstraints(List<String> ids) {
      throw new IllegalStateException("This store cannot reserve value constraints");
    }
    Inventory inventory() throws Exception;
    /**
     * Resolve caller-readable outside instances from the given identifiers.
     * Any identifier absent from the returned map is treated as restricted and never disclosed.
     */
    default Map<String, OutsideInstance> readableOutsideInstances(Set<String> ids) throws Exception {
      return Map.of();
    }
    /** Must recheck permission, location and revision, then use revision-qualified deletion. */
    Step delete(Entry entry) throws Exception;
  }
  /** The type of a standalone value constraint. */
  public static final String VALUE_CONSTRAINT = "value-constraint";
  /**
   * The types an inventory may hold. Any other type makes the inventory inconsistent, so a kind this
   * class does not recognize can never be deleted by accident.
   */
  private static final List<String> TYPES = List.of("folder", "template", "element", "field", "instance", VALUE_CONSTRAINT);
  /** The types every plan counts, including a plan for a folder that holds no value constraint. */
  private static final List<String> COUNTED_TYPES = TYPES.subList(0, 5);
  private final Store store;
  private final String userId;
  private final String rootId;
  public RecursiveFolderDeletion(Store store, String userId, String rootId) {
    this.store = store;
    this.userId = userId;
    this.rootId = rootId;
  }
  private record Checked(Plan plan, Map<String, Integer> constraintOrder) {}
  public Plan plan() throws Exception { return inspect(store.inventory(), true).plan(); }
  private Checked inspect(Inventory inventory, boolean resolveOutside) throws Exception {
    TreeMap<String, Entry> entries = new TreeMap<>();
    for (Entry entry : inventory.entries()) {
      if (entries.putIfAbsent(entry.id(), entry) != null || !TYPES.contains(entry.type()))
        throw new IllegalStateException("The folder inventory is inconsistent. Deletion stopped.");
    }
    if (!entries.containsKey(rootId)) throw new IllegalStateException("The selected folder no longer exists");
    Set<String> instances = new HashSet<>();
    entries.values().stream().filter(e -> e.type().equals("instance")).forEach(e -> instances.add(e.id()));
    Map<String, Long> counts = counts(entries.values().stream().anyMatch(e -> e.type().equals(VALUE_CONSTRAINT)));
    List<Item> items = new ArrayList<>();
    long restricted = 0, protectedFolders = 0, referenced = 0, blockedTemplates = 0, outsideCount = 0;
    long outsideRestrictedCount = 0;
    TreeMap<String, List<String>> references = new TreeMap<>();
    Map<String, Integer> order = constraintOrder(entries, inventory.references(), references);
    Map<String, List<String>> templateOutsideIds = new HashMap<>();
    Set<String> readableTemplateOutsideIds = new LinkedHashSet<>();
    for (Entry entry : entries.values()) {
      if (!entry.type().equals("template")) continue;
      List<String> found = inventory.references().get(entry.id());
      if (found == null || found.stream().anyMatch(Objects::isNull))
        throw new IllegalStateException("Template references could not be fully checked");
      List<String> ids = found.stream().distinct().sorted().toList();
      references.put(entry.id(), ids);
      List<String> out = ids.stream().filter(id -> !instances.contains(id)).toList();
      templateOutsideIds.put(entry.id(), out);
      if (resolveOutside && entry.readable() && !out.isEmpty()) {
        readableTemplateOutsideIds.addAll(out);
      }
    }
    Map<String, OutsideInstance> resolvedOutside = Map.of();
    if (resolveOutside && !readableTemplateOutsideIds.isEmpty()) {
      Map<String, OutsideInstance> raw = store.readableOutsideInstances(Collections.unmodifiableSet(readableTemplateOutsideIds));
      if (raw != null && !raw.isEmpty()) {
        Map<String, OutsideInstance> sanitized = new HashMap<>();
        for (String id : readableTemplateOutsideIds) {
          OutsideInstance candidate = raw.get(id);
          if (candidate != null && id.equals(candidate.id())) {
            String parentId = candidate.parentId() != null && !candidate.parentId().isBlank() ? candidate.parentId() : null;
            String parentName = parentId != null ? (candidate.parentName() != null ? candidate.parentName() : "") : null;
            sanitized.put(id, new OutsideInstance(id, candidate.name() != null ? candidate.name() : "", parentId, parentName));
          }
        }
        resolvedOutside = sanitized;
      }
    }
    Comparator<OutsideInstance> outsideOrder = Comparator
        .comparing((OutsideInstance o) -> o.name() == null ? "" : o.name(), String.CASE_INSENSITIVE_ORDER)
        .thenComparing(OutsideInstance::id);
    for (Entry entry : entries.values()) {
      counts.compute(entry.type(), (k, v) -> v + 1);
      // An item the caller may delete but whose references cannot be proved absent is reported as an
      // item this operation cannot delete. It is counted once, with the items the caller may not delete.
      boolean deletable = entry.deletable() && (!VALUE_CONSTRAINT.equals(entry.type()) || order.containsKey(entry.id()));
      if (!deletable) restricted++;
      if (entry.protectedFolder()) protectedFolders++;
      long inside = 0, outside = 0, outsideRestricted = 0;
      List<OutsideInstance> outsideDetails = List.of();
      if (entry.type().equals("template")) {
        List<String> ids = references.get(entry.id());
        List<String> out = templateOutsideIds.get(entry.id());
        if (ids == null || out == null)
          throw new IllegalStateException("Template references could not be fully checked");
        outside = out.size();
        inside = ids.size() - outside;
        if (!ids.isEmpty()) referenced++;
        if (outside > 0) {
          blockedTemplates++;
          if (resolveOutside && entry.readable()) {
            List<OutsideInstance> accessible = out.stream()
                .map(resolvedOutside::get)
                .filter(Objects::nonNull)
                .sorted(outsideOrder)
                .toList();
            outsideRestricted = outside - accessible.size();
            outsideDetails = accessible.size() <= MAX_OUTSIDE_INSTANCES
                ? List.copyOf(accessible)
                : List.copyOf(accessible.subList(0, MAX_OUTSIDE_INSTANCES));
          } else {
            outsideRestricted = outside;
          }
        }
        outsideCount += outside;
        outsideRestrictedCount += outsideRestricted;
      }
      items.add(new Item(entry.readable() ? entry.id() : null, entry.readable() ? entry.name() : null,
          entry.type(), entry.readable() && entries.containsKey(entry.parentId()) && entries.get(entry.parentId()).readable()
              ? entry.parentId() : null,
          entry.depth(), deletable, entry.protectedFolder(), inside, outside, outsideRestricted, outsideDetails));
    }
    // Include topology, both revisions, authorization and the actual reference identifiers; counts
    // alone would not detect a same-size replacement or an instance moved outside the tree.
    byte[] snapshot = JsonMapper.STRICT_MAPPER.writeValueAsBytes(List.of(userId, rootId, entries, references));
    String token = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(snapshot));
    return new Checked(new Plan(token, restricted == 0 && protectedFolders == 0 && blockedTemplates == 0,
        counts, items, restricted, protectedFolders, referenced, blockedTemplates, outsideCount,
        outsideRestrictedCount), order);
  }

  /**
   * Order constraints after their consumers. Field, element and template documents are already
   * removed in an earlier pass. A constraint may itself refer to another one or be its successor.
   * A missing inventory, an outside consumer or a cycle leaves a target without a position, blocking
   * the entire plan. Only the opaque confirmation digest incorporates private referrer identifiers.
   */
  private static Map<String, Integer> constraintOrder(Map<String, Entry> entries,
      Map<String, List<String>> inventory, Map<String, List<String>> confirmed) {
    Map<String, Set<String>> dependencies = new HashMap<>();
    Map<String, Integer> pending = new HashMap<>();
    for (Entry target : entries.values()) {
      if (!VALUE_CONSTRAINT.equals(target.type())) continue;
      List<String> ids = inventory.get(target.id());
      if (ids == null || ids.stream().anyMatch(id -> id == null || id.isBlank())) continue;
      List<String> unique = ids.stream().distinct().sorted().toList();
      confirmed.put(target.id(), unique);
      int count = 0;
      for (String id : unique) {
        Entry referrer = entries.get(id);
        if (referrer == null || !Set.of("field", "element", "template", VALUE_CONSTRAINT).contains(referrer.type())) {
          // No deletion inside the tree will ever satisfy this dependency.
          count++;
        } else if (VALUE_CONSTRAINT.equals(referrer.type())) {
          dependencies.computeIfAbsent(id, ignored -> new HashSet<>()).add(target.id());
          count++;
        }
      }
      pending.put(target.id(), count);
    }
    // Keep the graph's version order even if it records an additional predecessor edge.
    for (Entry entry : entries.values()) {
      String previous = entry.previousVersionId();
      if (VALUE_CONSTRAINT.equals(entry.type()) && previous != null && pending.containsKey(previous)
          && dependencies.computeIfAbsent(entry.id(), ignored -> new HashSet<>()).add(previous))
        pending.merge(previous, 1, Integer::sum);
    }
    Queue<String> ready = new PriorityQueue<>();
    pending.forEach((id, count) -> { if (count == 0) ready.add(id); });
    Map<String, Integer> order = new HashMap<>();
    while (!ready.isEmpty()) {
      String id = ready.remove();
      order.put(id, order.size());
      for (String target : dependencies.getOrDefault(id, Set.of())) {
        if (pending.merge(target, -1, Integer::sum) == 0) ready.add(target);
      }
    }
    return order;
  }

  /**
   * Deletes the confirmed inventory. The inventory is repeated first, and an IllegalStateException says
   * that the repeat could not be completed. Nothing has been deleted by then, since a failure while
   * deleting stops the deletion and is reported in the outcome.
   */
  public Outcome execute(String token) throws Exception {
    Inventory inventory = store.inventory();
    Checked checked = inspect(inventory, false);
    Plan current = checked.plan();
    Map<String, Long> deleted = counts(current.counts().containsKey(VALUE_CONSTRAINT));
    if (token == null || !MessageDigest.isEqual(current.token().getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8)))
      return new Outcome("changed", deleted, inventory.entries().size(), Reason.CHANGED);
    if (!current.allowed()) return new Outcome("blocked", deleted, inventory.entries().size(), Reason.BLOCKED);
    if (checked.constraintOrder().isEmpty()) return deleteMembers(inventory, checked, deleted, null);
    // Do not let an unauthorized or stale confirmation lock anything. Once ALL batches are
    // reserved, repeat the entire inventory to catch writes that beat the last reservation.
    // Stop well before the artifact server's 30-minute abandoned-reservation timeout.
    long deadline = System.nanoTime() + java.time.Duration.ofMinutes(25).toNanos();
    try (Reservation ignored = store.reserveConstraints(checked.constraintOrder().keySet().stream().sorted().toList())) {
      Inventory held = store.inventory();
      Checked confirmed = inspect(held, false);
      if (!current.token().equals(confirmed.plan().token()) || !confirmed.plan().allowed())
        return new Outcome("changed", deleted, held.entries().size(), Reason.CHANGED);
      return deleteMembers(held, confirmed, deleted, deadline);
    }
  }

  private Outcome deleteMembers(Inventory inventory, Checked checked, Map<String, Long> deleted,
                                @Nullable Long deadline) {
    Map<String, Integer> successors = successorsInside(inventory.entries());
    List<Entry> ordered = new ArrayList<>(inventory.entries());
    ordered.sort(Comparator.comparingInt(RecursiveFolderDeletion::rank)
        .thenComparingInt(e -> VALUE_CONSTRAINT.equals(e.type())
            ? constraintPosition(checked, e) : successors.getOrDefault(e.id(), 0))
        .thenComparing(Comparator.comparingInt(Entry::depth).reversed()).thenComparing(Entry::id));
    long remaining = ordered.size();
    for (Entry entry : ordered) {
      if (deadline != null && System.nanoTime() - deadline >= 0)
        return new Outcome("stopped", deleted, remaining, Reason.STOPPED);
      Step step;
      try { step = store.delete(entry); }
      catch (Exception e) {
        // Do not claim rollback or continue after an ambiguous network result. Re-inventory is the
        // only safe next action; the existing per-artifact outbox owns any pending store cleanup.
        return new Outcome("stopped", deleted, remaining, Reason.STOPPED);
      }
      if (!step.completed()) return new Outcome("stopped", deleted, remaining, step.reason());
      deleted.compute(entry.type(), (k, v) -> v + 1);
      remaining--;
    }
    return new Outcome("completed", deleted, 0, Reason.COMPLETED);
  }
  /**
   * A value constraint's position in the confirmed deletion order. An allowed plan orders every value
   * constraint it holds, so a missing position means the inventory is inconsistent. The sort fails before
   * any deletion begins.
   */
  private static int constraintPosition(Checked checked, Entry entry) {
    Integer position = checked.constraintOrder().get(entry.id());
    if (position == null)
      throw new IllegalStateException("The folder inventory is inconsistent. Deletion stopped.");
    return position;
  }
  /**
   * How many newer versions of each artifact the folder holds, along its longest chain of successors.
   * Deleting a version rewrites its successor's link to it, which moves the successor's revision past
   * the one the inventory confirmed. Deleting in ascending order of this count removes every
   * successor first, so no deletion changes an item that is still to be deleted.
   */
  private static Map<String, Integer> successorsInside(List<Entry> entries) {
    Map<String, Entry> byId = new HashMap<>();
    entries.forEach(e -> byId.put(e.id(), e));
    Map<String, Integer> successors = new HashMap<>();
    for (Entry entry : entries) {
      if (VALUE_CONSTRAINT.equals(entry.type())) continue; // ordered with binding dependencies
      // A corrupt, cyclic chain must not loop.
      Set<String> seen = new HashSet<>(Set.of(entry.id()));
      String previous = entry.previousVersionId();
      for (int distance = 1; previous != null && byId.containsKey(previous) && seen.add(previous); distance++) {
        successors.merge(previous, distance, Math::max);
        previous = byId.get(previous).previousVersionId();
      }
    }
    return successors;
  }
  /**
   * The deletion order of a type. Instances go first, then the schema artifacts, then value
   * constraints, which a schema artifact in the same tree may reference, and folders last.
   */
  private static int rank(Entry entry) {
    return switch (entry.type()) {
      case "instance" -> 0;
      case VALUE_CONSTRAINT -> 2;
      case "folder" -> 3;
      default -> 1;
    };
  }
  /**
   * A zero count for each type. A folder that holds no value constraint keeps the counts it had before
   * value constraints existed.
   */
  private static Map<String, Long> counts(boolean valueConstraints) {
    Map<String, Long> result = new LinkedHashMap<>();
    COUNTED_TYPES.forEach(t -> result.put(t, 0L));
    if (valueConstraints) result.put(VALUE_CONSTRAINT, 0L);
    return result;
  }
}
