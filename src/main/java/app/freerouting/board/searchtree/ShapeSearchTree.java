package app.freerouting.board.searchtree;

import app.freerouting.autoroute.expansion.CompleteFreeSpaceExpansionRoom;
import app.freerouting.autoroute.expansion.IncompleteFreeSpaceExpansionRoom;
import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.model.items.DrillItem;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.ObstacleArea;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.structure.AngleRestriction;
import app.freerouting.board.model.structure.BoardOutline;
import app.freerouting.board.model.structure.Unit;
import app.freerouting.board.trace.PolylineTrace;
import app.freerouting.datastructures.ArrayStack;
import app.freerouting.datastructures.MinAreaTree;
import app.freerouting.datastructures.QueryRegionRecorder;
import app.freerouting.datastructures.ShapeTree;
import app.freerouting.datastructures.Signum;
import app.freerouting.geometry.planar.Circle;
import app.freerouting.geometry.planar.ConvexShape;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.geometry.planar.IntBox;
import app.freerouting.geometry.planar.IntOctagon;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.geometry.planar.Line;
import app.freerouting.geometry.planar.LineSegment;
import app.freerouting.geometry.planar.Point;
import app.freerouting.geometry.planar.Polyline;
import app.freerouting.geometry.planar.RegularTileShape;
import app.freerouting.geometry.planar.Shape;
import app.freerouting.geometry.planar.ShapeBoundingDirections;
import app.freerouting.geometry.planar.Side;
import app.freerouting.geometry.planar.Simplex;
import app.freerouting.geometry.planar.TileShape;
import app.freerouting.logger.FRLogger;
import app.freerouting.rules.BoardRules;
import app.freerouting.rules.ClearanceMatrix;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.locks.Lock;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Elementary geometric search functions making direct use of the MinAreaTree in the package
 * datastructures.
 */
public class ShapeSearchTree extends MinAreaTree {

  private static final int DRILL_HOLE_CLEARANCE_MARGIN = 10;

  /**
   * Reusable nearest-first queues for complete-shape queries, one per caller thread. Static, so a
   * queue never keeps a tree reachable from its thread; {@link #releaseNearQueue} empties it.
   */
  private static final ThreadLocal<PriorityQueue<NearNode>> NEAR_QUEUE =
      ThreadLocal.withInitial(PriorityQueue::new);

  /**
   * Returns an empty nearest-first queue for a complete-shape walk. Must be returned with {@link
   * #releaseNearQueue} in a finally block. A nested walk on the same thread gets its own queue.
   */
  protected static PriorityQueue<NearNode> acquireNearQueue() {
    PriorityQueue<NearNode> queue = NEAR_QUEUE.get();
    if (!queue.isEmpty()) {
      return new PriorityQueue<>();
    }
    return queue;
  }

  /** Empties a queue from {@link #acquireNearQueue}, so it holds no tree nodes. */
  protected static void releaseNearQueue(PriorityQueue<NearNode> queue) {
    queue.clear();
  }

  /** Returns true if this thread's nearest-first queue holds no nodes (for tests). */
  static boolean nearQueueIsEmpty() {
    return NEAR_QUEUE.get().isEmpty();
  }

  /**
   * A node waiting in a nearest-first walk, keyed by the squared gap between its bounding box and
   * the shape a free-space room must contain. A node's gap is at most the gap of every leaf below
   * it, and inner nodes go before leaves at equal gap, so the walk meets the leaves in the order of
   * (gap, {@link Leaf} order) whatever the tree structure is.
   */
  protected record NearNode(long gap, long order, TreeNode node) implements Comparable<NearNode> {

    /** Order of an inner node: before every leaf at equal gap, equal to other inner nodes. */
    private static final long INNER_ORDER = Long.MIN_VALUE;

    /** Order of a leaf without a precomputed key: compared with {@link Leaf#compareTo}. */
    private static final long UNKEYED_ORDER = -1;

    /** Creates the entry of node for a walk around target. */
    public static NearNode of(TreeNode node, IntBox target) {
      return new NearNode(squaredGap(node.boundingShape, target), orderOf(node), node);
    }

    @Override
    public int compareTo(NearNode other) {
      int result = Long.compare(gap, other.gap);
      if (result != 0) {
        return result;
      }
      if (order != UNKEYED_ORDER && other.order != UNKEYED_ORDER) {
        return Long.compare(order, other.order);
      }
      boolean leaf = node instanceof Leaf;
      if (leaf != other.node instanceof Leaf) {
        return leaf ? 1 : -1;
      }
      return leaf ? ((Leaf) node).compareTo((Leaf) other.node) : 0;
    }

    /**
     * Returns a non-negative key whose order is the {@link Leaf} order, so the queue compares
     * primitives instead of calling {@link ShapeTree.Storable#compareTo} on every sift. Rooms come
     * before items and both sort by descending id (see {@link Item#compareTo} and {@link
     * CompleteFreeSpaceExpansionRoom#compareTo}), then by ascending shape index. Leaves of other
     * objects, or with ids or indices outside the range where those differences cannot overflow,
     * get {@link #UNKEYED_ORDER} and keep the original comparison.
     */
    private static long orderOf(TreeNode node) {
      if (!(node instanceof Leaf leaf)) {
        return INNER_ORDER;
      }
      long tier;
      int id;
      if (leaf.object instanceof Item item) {
        tier = 1;
        id = item.getId();
      } else if (leaf.object instanceof CompleteFreeSpaceExpansionRoom room) {
        tier = 0;
        id = room.getId();
      } else {
        return UNKEYED_ORDER;
      }
      int index = leaf.shapeIndexInObject;
      if (id < 0 || index < 0) {
        return UNKEYED_ORDER;
      }
      return (tier << 62) | ((long) (Integer.MAX_VALUE - id) << 31) | index;
    }

    private static long squaredGap(RegularTileShape shape, IntBox target) {
      long minX;
      long minY;
      long maxX;
      long maxY;
      if (shape instanceof IntOctagon octagon) {
        minX = octagon.leftX;
        minY = octagon.bottomY;
        maxX = octagon.rightX;
        maxY = octagon.topY;
      } else {
        IntBox box = shape instanceof IntBox intBox ? intBox : shape.boundingBox();
        minX = box.ll.x;
        minY = box.ll.y;
        maxX = box.ur.x;
        maxY = box.ur.y;
      }
      long dx = Math.max(0, Math.max(minX - target.ur.x, target.ll.x - maxX));
      long dy = Math.max(0, Math.max(minY - target.ur.y, target.ll.y - maxY));
      return dx * dx + dy * dy;
    }
  }

  /** Reusable result list for spatial overlap queries, isolated per caller thread. */
  private static final ThreadLocal<List<Leaf>> QUERY_LEAF_BUFFER =
      ThreadLocal.withInitial(() -> new ArrayList<>(128));

  /** Tags each leaf with the layer of its shape so traversals can skip other-layer subtrees. */
  @Override
  protected long leafLayerMask(ShapeTree.Storable object, int index) {
    if (object instanceof SearchTreeObject searchTreeObject) {
      return layerBit(searchTreeObject.shapeLayer(index));
    }
    return -1L;
  }

  /**
   * The clearance class number for which the shapes of this tree is compensated. If
   * compensatedClearanceClassNo = 0, the shapes are not compensated.
   */
  public final int compensatedClearanceClassNo;

  public final String key;
  protected final BasicBoard board;

  /**
   * Creates a new ShapeSearchTree. compensatedClearanceClassNo is the clearance class number for
   * which the shapes of this tree is compensated. If compensatedClearanceClassNo = 0, the shapes
   * are not compensated.
   */
  ShapeSearchTree(
      ShapeBoundingDirections directions, BasicBoard board, int compensatedClearanceClassNo) {
    super(directions);
    this.compensatedClearanceClassNo = compensatedClearanceClassNo;
    this.board = board;
    key = getKey(this, directions, compensatedClearanceClassNo);
  }

  /** GetKey. */
  public static String getKey(
      ShapeSearchTree searchTree, ShapeBoundingDirections directions, int clearanceClass) {
    return searchTree.getClass().getSimpleName()
        + "_"
        + directions.getClass().getSimpleName().replaceAll("BoundingDirections", "")
        + "_cc"
        + clearanceClass;
  }

  @Override
  public String toString() {
    return key;
  }

  /** Returns, if for the shapes stored in this tree clearance compensation is used. */
  public boolean isClearanceCompensationUsed() {
    return this.compensatedClearanceClassNo > 0;
  }

  /**
   * Return the clearance compensation value of clearanceClassIndex to the clearance compensation
   * class of this search tree with on layer layer. Returns 0, if no clearance compensation is used
   * for this tree.
   */
  public int clearanceCompensationValue(int clearanceClassIndex, int layer) {
    if (clearanceClassIndex <= 0) {
      return 0;
    }
    int result =
        board.rules.clearanceMatrix.getValue(
                clearanceClassIndex, this.compensatedClearanceClassNo, layer, false)
            - board.rules.clearanceMatrix.clearanceCompensationValue(
                this.compensatedClearanceClassNo, layer);
    return Math.max(result, 0);
  }

  /**
   * Clearance still needed between two shapes already prepared for this tree. For arbitrary class
   * matrices, their compensation radii need not add up to the pairwise clearance. Never shrink
   * prepared shapes when they already provide more clearance than required.
   */
  public int additionalClearance(int firstClass, int secondClass, int layer) {
    if (!isClearanceCompensationUsed()) {
      return board.clearanceValue(firstClass, secondClass, layer);
    }
    // Keep the compensated convention: the callers supply their geometric rounding guards.
    // The explicit (uncompensated) path retains its existing matrix safety margin.
    int clearance = board.rules.clearanceMatrix.getValue(firstClass, secondClass, layer, false);
    return Math.max(
        0,
        clearance
            - clearanceCompensationValue(firstClass, layer)
            - clearanceCompensationValue(secondClass, layer));
  }

  @Override
  public void insert(ShapeTree.Storable obj) {
    super.insert(obj);
    if (obj instanceof Item item) {
      noteEntriesChanged(item.getSearchTreeEntries(this));
    }
  }

  @Override
  public void remove(Leaf[] entries) {
    noteEntriesChanged(entries);
    super.remove(entries);
  }

  /**
   * Stamps the entries in the board's change grid, if the board has one. Every item is in the
   * default tree, so its entries there locate each change; the other trees hold the same items with
   * other clearance compensation and are rebuilt without the board changing.
   */
  private void noteEntriesChanged(Leaf[] entries) {
    SearchTreeChangeGrid grid = board != null ? board.attachedChangeGrid() : null;
    if (grid != null && isDefaultTree()) {
      grid.entriesChanged(entries);
    }
  }

  private boolean isDefaultTree() {
    return board != null
        && board.searchTreeManager != null
        && board.searchTreeManager.getDefaultTree() == this;
  }

  /**
   * Changes are located by their default-tree entries ({@link #noteEntriesChanged}), so a query of
   * another tree counts as a read of the whole board.
   */
  @Override
  protected void recordQuery(RegularTileShape shape, long layerBits) {
    if (isDefaultTree()) {
      QueryRegionRecorder.recordQuery(shape, layerBits);
    } else {
      QueryRegionRecorder.recordEverything();
    }
  }

  /**
   * Changes the tree entries from keepAtStartCount + 1 to newShapeCount - 1 - keepAtEndCount to
   * changedEntries. Special implementation for change_trace for performance reasons
   */
  public void changeEntries(
      PolylineTrace obj, Polyline newPolyline, int keepAtStartCount, int keepAtEndCount) {
    Lock lock = writeLock();
    lock.lock();
    try {
      changeEntriesUnlocked(obj, newPolyline, keepAtStartCount, keepAtEndCount);
    } finally {
      lock.unlock();
    }
  }

  private void changeEntriesUnlocked(
      PolylineTrace obj, Polyline newPolyline, int keepAtStartCount, int keepAtEndCount) {
    // calculate the shapes of newPolyline from keepAtStartCount to
    // newShapeCount - keepAtEndCount - 1;
    int compensatedHalfWidth =
        obj.getHalfWidth()
            + this.clearanceCompensationValue(obj.clearanceClassIndex(), obj.getLayer());
    TileShape[] changedShapes =
        this.offsetShapes(
            newPolyline,
            compensatedHalfWidth,
            keepAtStartCount,
            newPolyline.lines.length - 1 - keepAtEndCount);
    int oldShapeCount = obj.treeShapeCount(this);
    int newShapeCount = changedShapes.length + keepAtStartCount + keepAtEndCount;
    Leaf[] newLeafArr = new Leaf[newShapeCount];
    TileShape[] newPrecalculatedTreeShapes = new TileShape[newShapeCount];
    Leaf[] oldEntries = obj.getSearchTreeEntries(this);
    noteEntriesChanged(oldEntries);
    for (int i = 0; i < keepAtStartCount; i++) {
      newLeafArr[i] = oldEntries[i];
      newPrecalculatedTreeShapes[i] = obj.getTreeShape(this, i);
    }
    for (int i = keepAtStartCount; i < oldShapeCount - keepAtEndCount; i++) {
      removeLeaf(oldEntries[i]);
    }
    for (int i = 0; i < keepAtEndCount; i++) {
      int newIndex = newShapeCount - keepAtEndCount + i;
      int oldIndex = oldShapeCount - keepAtEndCount + i;

      newLeafArr[newIndex] = oldEntries[oldIndex];
      newLeafArr[newIndex].shapeIndexInObject = newIndex;
      newPrecalculatedTreeShapes[newIndex] = obj.getTreeShape(this, oldIndex);
    }

    // correct the precalculated tree shapes first, because it is used in
    // this.insert
    System.arraycopy(
        changedShapes, 0, newPrecalculatedTreeShapes, keepAtStartCount, changedShapes.length);
    obj.setPrecalculatedTreeShapes(newPrecalculatedTreeShapes, this);

    for (int i = keepAtStartCount; i < newShapeCount - keepAtEndCount; i++) {
      newLeafArr[i] = insert(obj, i);
    }
    obj.setSearchTreeEntries(newLeafArr, this);
    noteEntriesChanged(newLeafArr);
  }

  /**
   * Merges the tree entries from fromTrace in front of toTrace. Special implementation for combine
   * trace for performance reasons.
   */
  public void mergeEntriesInFront(
      PolylineTrace fromTrace,
      PolylineTrace toTrace,
      Polyline joinedPolyline,
      int fromEntryNo,
      int toEntryNo) {
    Lock lock = writeLock();
    lock.lock();
    try {
      mergeEntriesInFrontUnlocked(fromTrace, toTrace, joinedPolyline, fromEntryNo, toEntryNo);
    } finally {
      lock.unlock();
    }
  }

  private void mergeEntriesInFrontUnlocked(
      PolylineTrace fromTrace,
      PolylineTrace toTrace,
      Polyline joinedPolyline,
      int fromEntryNo,
      int toEntryNo) {
    boolean changeOrder = fromTrace.firstCorner().equals(toTrace.firstCorner());
    // remove the last or first tree entry from fromTrace and the
    // first tree entry from toTrace, because they will be replaced by
    // the new link entries.
    int fromShapeCountMinus1 = fromTrace.tileShapeCount() - 1;
    int removeNo;
    if (changeOrder) {
      removeNo = 0;
    } else {
      removeNo = fromShapeCountMinus1;
    }
    Leaf[] fromTraceEntries = fromTrace.getSearchTreeEntries(this);
    Leaf[] toTraceEntries = toTrace.getSearchTreeEntries(this);
    noteEntriesChanged(fromTraceEntries);
    noteEntriesChanged(toTraceEntries);
    removeLeaf(fromTraceEntries[removeNo]);
    removeLeaf(toTraceEntries[0]);
    TileShape[] linkShapes =
        this.offsetShapes(
            joinedPolyline,
            toTrace.getHalfWidth()
                + this.clearanceCompensationValue(
                    toTrace.clearanceClassIndex(), toTrace.getLayer()),
            fromEntryNo,
            toEntryNo);
    int newShapeCount = fromTraceEntries.length + linkShapes.length + toTraceEntries.length - 2;
    Leaf[] newLeafArr = new Leaf[newShapeCount];
    int oldToShapeCount = toTraceEntries.length;
    TileShape[] newPrecalculatedTreeShapes = new TileShape[newShapeCount];
    // transfer the tree entries except the last or first from fromTrace to
    // toTrace
    for (int i = 0; i < fromShapeCountMinus1; i++) {
      int fromNo;
      if (changeOrder) {
        fromNo = fromShapeCountMinus1 - i;
      } else {
        fromNo = i;
      }
      newPrecalculatedTreeShapes[i] = fromTrace.getTreeShape(this, fromNo);
      newLeafArr[i] = fromTraceEntries[fromNo];
      newLeafArr[i].object = toTrace;
      newLeafArr[i].shapeIndexInObject = i;
    }
    for (int i = 1; i < oldToShapeCount; i++) {
      int currentInd = fromShapeCountMinus1 + linkShapes.length + i - 1;
      newPrecalculatedTreeShapes[currentInd] = toTrace.getTreeShape(this, i);
      newLeafArr[currentInd] = toTraceEntries[i];
      newLeafArr[currentInd].shapeIndexInObject = currentInd;
    }

    // correct the precalculated tree shapes first, because it is used in
    // this.insert
    for (int i = 0; i < linkShapes.length; i++) {
      int currentInd = fromShapeCountMinus1 + i;
      newPrecalculatedTreeShapes[currentInd] = linkShapes[i];
    }
    toTrace.setPrecalculatedTreeShapes(newPrecalculatedTreeShapes, this);

    // create the new link entries
    for (int i = 0; i < linkShapes.length; i++) {
      int currentInd = fromShapeCountMinus1 + i;
      newLeafArr[currentInd] = insert(toTrace, currentInd);
    }

    toTrace.setSearchTreeEntries(newLeafArr, this);
    noteEntriesChanged(newLeafArr);
  }

  /**
   * Merges the tree entries from fromTrace to the end of toTrace. Special implementation for
   * combine trace for performance reasons.
   */
  public void mergeEntriesAtEnd(
      PolylineTrace fromTrace,
      PolylineTrace toTrace,
      Polyline joinedPolyline,
      int fromEntryNo,
      int toEntryNo) {
    Lock lock = writeLock();
    lock.lock();
    try {
      mergeEntriesAtEndUnlocked(fromTrace, toTrace, joinedPolyline, fromEntryNo, toEntryNo);
    } finally {
      lock.unlock();
    }
  }

  private void mergeEntriesAtEndUnlocked(
      PolylineTrace fromTrace,
      PolylineTrace toTrace,
      Polyline joinedPolyline,
      int fromEntryNo,
      int toEntryNo) {
    boolean changeOrder = fromTrace.lastCorner().equals(toTrace.lastCorner());
    Leaf[] fromTraceEntries = fromTrace.getSearchTreeEntries(this);
    Leaf[] toTraceEntries = toTrace.getSearchTreeEntries(this);
    noteEntriesChanged(fromTraceEntries);
    noteEntriesChanged(toTraceEntries);
    // remove the last or first tree entry from fromTrace and the
    // last tree entry from toTrace, because they will be replaced by
    // the new link entries.
    int toShapeCountMinus1 = toTrace.tileShapeCount() - 1;
    removeLeaf(toTraceEntries[toShapeCountMinus1]);
    int removeNo;
    if (changeOrder) {
      removeNo = fromTrace.tileShapeCount() - 1;
    } else {
      removeNo = 0;
    }
    removeLeaf(fromTraceEntries[removeNo]);
    TileShape[] linkShapes =
        this.offsetShapes(
            joinedPolyline,
            toTrace.getHalfWidth()
                + this.clearanceCompensationValue(
                    toTrace.clearanceClassIndex(), toTrace.getLayer()),
            fromEntryNo,
            toEntryNo);
    int newShapeCount = fromTraceEntries.length + linkShapes.length + toTraceEntries.length - 2;
    Leaf[] newLeafArr = new Leaf[newShapeCount];
    TileShape[] newPrecalculatedTreeShapes = new TileShape[newShapeCount];
    // transfer the tree entries except the last from the old shapes
    // of toTrace to the new shapes of toTrace
    for (int i = 0; i < toShapeCountMinus1; i++) {
      newPrecalculatedTreeShapes[i] = toTrace.getTreeShape(this, i);
      newLeafArr[i] = toTraceEntries[i];
    }

    for (int i = 1; i < fromTraceEntries.length; i++) {
      int currentInd = toShapeCountMinus1 + linkShapes.length + i - 1;
      int fromNo;
      if (changeOrder) {
        fromNo = fromTraceEntries.length - i - 1;
      } else {
        fromNo = i;
      }
      newPrecalculatedTreeShapes[currentInd] = fromTrace.getTreeShape(this, fromNo);
      newLeafArr[currentInd] = fromTraceEntries[fromNo];
      newLeafArr[currentInd].object = toTrace;
      newLeafArr[currentInd].shapeIndexInObject = currentInd;
    }

    // correct the precalculated tree shapes first, because it is used in
    // this.insert
    for (int i = 0; i < linkShapes.length; i++) {
      int currentInd = toShapeCountMinus1 + i;
      newPrecalculatedTreeShapes[currentInd] = linkShapes[i];
    }
    toTrace.setPrecalculatedTreeShapes(newPrecalculatedTreeShapes, this);

    // create the new link entries
    for (int i = 0; i < linkShapes.length; i++) {
      int currentInd = toShapeCountMinus1 + i;
      newLeafArr[currentInd] = insert(toTrace, currentInd);
    }
    toTrace.setSearchTreeEntries(newLeafArr, this);
    noteEntriesChanged(newLeafArr);
  }

  /**
   * Transfers tree entries from fromTrace to start and endPiece after a middle piece was cut out.
   * Special implementation for ShapeTraceEntries.fast_cutout_trace for performance reasons.
   */
  public void reuseEntriesAfterCutout(
      PolylineTrace fromTrace, PolylineTrace startPiece, PolylineTrace endPiece) {
    Lock lock = writeLock();
    lock.lock();
    try {
      reuseEntriesAfterCutoutUnlocked(fromTrace, startPiece, endPiece);
    } finally {
      lock.unlock();
    }
  }

  private void reuseEntriesAfterCutoutUnlocked(
      PolylineTrace fromTrace, PolylineTrace startPiece, PolylineTrace endPiece) {
    Leaf[] startPieceLeafArr = new Leaf[startPiece.polyline().lines.length - 2];
    Leaf[] fromTraceEntries = fromTrace.getSearchTreeEntries(this);
    noteEntriesChanged(fromTraceEntries);
    // transfer the entries at the start of fromTrace to startPiece.
    for (int i = 0; i < startPieceLeafArr.length - 1; i++) {
      startPieceLeafArr[i] = fromTraceEntries[i];
      startPieceLeafArr[i].object = startPiece;
      startPieceLeafArr[i].shapeIndexInObject = i;
      fromTraceEntries[i] = null;
    }
    startPieceLeafArr[startPieceLeafArr.length - 1] =
        insert(startPiece, startPieceLeafArr.length - 1);

    // create the last tree entry of the start piece.

    Leaf[] endPieceLeafArr = new Leaf[endPiece.polyline().lines.length - 2];

    // create the first tree entry of the end piece.
    endPieceLeafArr[0] = insert(endPiece, 0);

    for (int i = 1; i < endPieceLeafArr.length; i++) {
      int fromIndex = fromTraceEntries.length - endPieceLeafArr.length + i;
      endPieceLeafArr[i] = fromTraceEntries[fromIndex];
      endPieceLeafArr[i].object = endPiece;
      endPieceLeafArr[i].shapeIndexInObject = i;
      fromTraceEntries[fromIndex] = null;
    }

    startPiece.setSearchTreeEntries(startPieceLeafArr, this);
    endPiece.setSearchTreeEntries(endPieceLeafArr, this);
    noteEntriesChanged(startPieceLeafArr);
    noteEntriesChanged(endPieceLeafArr);
  }

  /**
   * Puts all items in the tree overlapping with shape on layer layer into obstacles. If layer
   * {@literal <} 0, the layer is ignored.
   */
  public void overlappingObjects(
      ConvexShape shape, int layer, int[] ignoreNetNos, Set<SearchTreeObject> obstacles) {
    Collection<TreeEntry> treeEntries = new LinkedList<>();
    // A naturally ordered set sorts the objects itself: the entries need not come in leaf order.
    boolean inLeafOrder =
        !(obstacles instanceof SortedSet<?> sortedSet && sortedSet.comparator() == null);
    Lock lock = readLock();
    lock.lock();
    try {
      overlappingTreeEntriesUnlocked(shape, layer, ignoreNetNos, treeEntries, null, inLeafOrder);
    } finally {
      lock.unlock();
    }
    if (obstacles != null) {
      for (TreeEntry currentEntry : treeEntries) {
        obstacles.add((SearchTreeObject) currentEntry.object);
      }
    }
  }

  /**
   * Returns the objects on layer layer which overlap shape and for which accept answers true. If
   * layer {@literal <} 0, the layer is ignored.
   *
   * <p>The result is the one of {@link #overlappingObjects(ConvexShape, int)} filtered by accept,
   * but accept runs before the exact intersection test, so that the objects it rejects never reach
   * that test. accept must therefore depend on nothing but its argument.
   */
  public Set<SearchTreeObject> overlappingObjects(
      ConvexShape shape, int layer, java.util.function.Predicate<SearchTreeObject> accept) {
    Set<SearchTreeObject> result = new TreeSet<>();
    RegularTileShape bounds = shape == null ? null : shape.boundingShape(boundingDirections);
    if (bounds == null) {
      FRLogger.warn("ShapeSearchTree.overlaps: shape not bounded");
      return result;
    }
    boolean is45Degree = shape instanceof IntOctagon;
    Lock lock = readLock();
    lock.lock();
    List<Leaf> leaves = QUERY_LEAF_BUFFER.get();
    try {
      leaves.clear();
      this.collectOverlapsUnlocked(bounds, leaves);
      for (Leaf currentLeaf : leaves) {
        SearchTreeObject currentObject = (SearchTreeObject) currentLeaf.object;
        int shapeIndex = currentLeaf.shapeIndexInObject;
        if ((layer >= 0 && currentObject.shapeLayer(shapeIndex) != layer)
            || result.contains(currentObject)
            || !accept.test(currentObject)) {
          continue;
        }
        TileShape currentShape = currentObject.getTreeShape(this, shapeIndex);
        // Same test as overlappingTreeEntriesUnlocked: two octagons that overlap by their
        // bounding octagons overlap.
        if ((is45Degree && currentShape instanceof IntOctagon) || currentShape.intersects(shape)) {
          result.add(currentObject);
        }
      }
    } finally {
      leaves.clear();
      lock.unlock();
    }
    return result;
  }

  /**
   * Returns all SearchTreeObjects on layer layer, which overlap with shape. If layer {@literal <}
   * 0, the layer is ignored
   */
  public Set<SearchTreeObject> overlappingObjects(ConvexShape shape, int layer) {
    Set<SearchTreeObject> result = new TreeSet<>();
    this.overlappingObjects(shape, layer, new int[0], result);
    return result;
  }

  /**
   * Returns the objects with a shape on layer layer which overlaps a tree shape of area containing
   * one of their points, or null if area is not in this tree. points gives the points of an object,
   * or null to leave the object out. If layer {@literal <} 0, the layer is ignored.
   *
   * <p>The result is the one of calling {@link #overlappingObjects(ConvexShape, int)} for each tree
   * shape of area and keeping the objects with a point in that shape. But the tree is traversed
   * once for the bounding shape of area, then once for each point, instead of once for each tree
   * shape of area. points must depend on nothing but its argument.
   *
   * <p>An object for which byShape is true is kept instead when one of its tree shapes on layer
   * overlaps a tree shape of area with a positive area, wherever its points are.
   */
  public Set<SearchTreeObject> overlappingObjectsWithPointIn(
      Item area,
      int layer,
      Function<SearchTreeObject, Point[]> points,
      Predicate<SearchTreeObject> byShape) {
    Lock lock = readLock();
    lock.lock();
    List<Leaf> leaves = QUERY_LEAF_BUFFER.get();
    try {
      Leaf[] areaLeaves = area.getSearchTreeEntries(this);
      if (areaLeaves == null) {
        return null;
      }
      RegularTileShape areaBounds = null;
      for (Leaf areaLeaf : areaLeaves) {
        if (areaLeaf != null) {
          areaBounds =
              areaBounds == null
                  ? areaLeaf.boundingShape
                  : areaBounds.union(areaLeaf.boundingShape);
        }
      }
      Set<SearchTreeObject> result = new TreeSet<>();
      if (areaBounds == null) {
        return result;
      }
      List<Leaf> pointLeaves = new ArrayList<>();
      leaves.clear();
      this.collectOverlapsUnlocked(areaBounds, leaves);
      for (Leaf currentLeaf : leaves) {
        SearchTreeObject currentObject = (SearchTreeObject) currentLeaf.object;
        int shapeIndex = currentLeaf.shapeIndexInObject;
        if ((layer >= 0 && currentObject.shapeLayer(shapeIndex) != layer)
            || result.contains(currentObject)) {
          continue;
        }
        if (byShape.test(currentObject)) {
          TileShape objectShape = currentObject.getTreeShape(this, shapeIndex);
          pointLeaves.clear();
          this.collectOverlapsUnlocked(currentLeaf.boundingShape, pointLeaves);
          for (Leaf areaLeaf : pointLeaves) {
            if (areaLeaf.object == area
                && area.getTreeShape(this, areaLeaf.shapeIndexInObject)
                        .intersection(objectShape)
                        .dimension()
                    == 2) {
              result.add(currentObject);
              break;
            }
          }
          continue;
        }
        Point[] objectPoints = points.apply(currentObject);
        if (objectPoints == null) {
          continue;
        }
        TileShape leafShape = null;
        search:
        for (Point point : objectPoints) {
          pointLeaves.clear();
          this.collectOverlapsUnlocked(
              point.surroundingBox().boundingShape(boundingDirections), pointLeaves);
          for (Leaf areaLeaf : pointLeaves) {
            if (areaLeaf.object != area
                || !currentLeaf.boundingShape.intersects(areaLeaf.boundingShape)) {
              continue;
            }
            TileShape areaShape = area.getTreeShape(this, areaLeaf.shapeIndexInObject);
            if (!areaShape.contains(point)) {
              continue;
            }
            if (leafShape == null) {
              leafShape = currentObject.getTreeShape(this, shapeIndex);
            }
            // Same test as overlappingTreeEntriesUnlocked: two octagons that overlap by their
            // bounding octagons overlap.
            if ((areaShape instanceof IntOctagon && leafShape instanceof IntOctagon)
                || leafShape.intersects(areaShape)) {
              result.add(currentObject);
              break search;
            }
          }
        }
      }
      return result;
    } finally {
      leaves.clear();
      lock.unlock();
    }
  }

  /**
   * Puts all tree entries overlapping with shape on layer layer into the list obstacles. If layer
   * {@literal <} 0, the layer is ignored.
   */
  public void overlappingTreeEntries(
      ConvexShape shape, int layer, Collection<TreeEntry> treeEntries) {
    overlappingTreeEntries(shape, layer, new int[0], treeEntries);
  }

  /**
   * Puts all tree entries overlapping with shape on layer layer into the list obstacles. If layer
   * {@literal <} 0, the layer is ignored. treeEntries with object containing a net number of
   * ignoreNetNos are ignored.
   */
  public void overlappingTreeEntries(
      ConvexShape shape, int layer, int[] ignoreNetNos, Collection<TreeEntry> treeEntries) {
    Lock lock = readLock();
    lock.lock();
    try {
      overlappingTreeEntriesUnlocked(shape, layer, ignoreNetNos, treeEntries);
    } finally {
      lock.unlock();
    }
  }

  private void overlappingTreeEntriesUnlocked(
      ConvexShape shape, int layer, int[] ignoreNetNos, Collection<TreeEntry> treeEntries) {
    overlappingTreeEntriesUnlocked(shape, layer, ignoreNetNos, treeEntries, null);
  }

  private void overlappingTreeEntriesUnlocked(
      ConvexShape shape,
      int layer,
      int[] ignoreNetNos,
      Collection<TreeEntry> treeEntries,
      Item obstaclesOf) {
    overlappingTreeEntriesUnlocked(shape, layer, ignoreNetNos, treeEntries, obstaclesOf, true);
  }

  /**
   * Puts the tree entries overlapping with shape into treeEntries, in leaf order when inLeafOrder
   * is set, in tree traversal order otherwise.
   */
  private void overlappingTreeEntriesUnlocked(
      ConvexShape shape,
      int layer,
      int[] ignoreNetNos,
      Collection<TreeEntry> treeEntries,
      Item obstaclesOf,
      boolean inLeafOrder) {
    if (shape == null) {
      return;
    }
    if (treeEntries == null) {
      FRLogger.warn("ShapeSearchTree.overlaps: obstacleEntries is null");
      return;
    }
    RegularTileShape bounds = shape.boundingShape(boundingDirections);
    if (bounds == null) {
      FRLogger.warn("ShapeSearchTree.overlaps: shape not bounded");
      return;
    }
    List<Leaf> tmpList = QUERY_LEAF_BUFFER.get();
    tmpList.clear();
    boolean is45Degree = shape instanceof IntOctagon;
    try {
      // Filter in traversal order, then sort only the kept leaves: the same order as sorting all
      // candidates first, for a fraction of the comparisons. Subtrees without the layer are
      // skipped.
      this.overlapsUnsortedUnlocked(bounds, layer >= 0 ? layerBit(layer) : -1L, tmpList);
      int keptCount = 0;
      for (int leafIndex = 0; leafIndex < tmpList.size(); leafIndex++) {
        Leaf currentLeaf = tmpList.get(leafIndex);
        SearchTreeObject currentObject = (SearchTreeObject) currentLeaf.object;
        int shapeIndex = currentLeaf.shapeIndexInObject;
        boolean ignoreObject = layer >= 0 && currentObject.shapeLayer(shapeIndex) != layer;
        if (!ignoreObject) {
          for (int i = 0; i < ignoreNetNos.length; i++) {
            if (!currentObject.isObstacle(ignoreNetNos[i])) {
              ignoreObject = true;
            }
          }
        }
        if (!ignoreObject
            && obstaclesOf != null
            && (!(currentObject instanceof Item currentItem)
                || currentItem == obstaclesOf
                || !currentItem.isObstacle(obstaclesOf))) {
          ignoreObject = true;
        }
        if (!ignoreObject) {
          TileShape currentShape = currentObject.getTreeShape(this, currentLeaf.shapeIndexInObject);
          boolean addItem;
          if (is45Degree && currentShape instanceof IntOctagon) {
            // in this case the check for intersection is redundant and
            // therefore skipped for performance reasons
            addItem = true;
          } else {
            addItem = currentShape.intersects(shape);
          }
          if (addItem) {
            tmpList.set(keptCount++, currentLeaf);
          }
        }
      }
      List<Leaf> keptLeaves = tmpList.subList(0, keptCount);
      if (inLeafOrder) {
        keptLeaves.sort(null);
      }
      for (Leaf currentLeaf : keptLeaves) {
        treeEntries.add(
            new TreeEntry((SearchTreeObject) currentLeaf.object, currentLeaf.shapeIndexInObject));
      }
    } finally {
      tmpList.clear();
    }
  }

  /**
   * Appends entries overlapping the query, including clearance, without clearing the destination.
   *
   * <p>The shape must use this tree's geometry convention: raw geometry for an uncompensated tree,
   * already compensated geometry for a compensated tree. In the latter case the query and indexed
   * shapes already account for clearance; expanding them again would count it twice. Use a tree
   * compensated for the query's clearance class when querying mixed clearance classes. Compensation
   * for a different query class need not represent its pairwise clearance rules; those queries add
   * only the pairwise clearance not already represented by the two prepared shapes. Excess
   * compensation remains conservative; prepared shapes are never shrunk. The explicit path retains
   * the half-clearance expansions and safety margin. If layer is negative, all layers are queried.
   */
  public void overlappingTreeEntriesWithClearance(
      ConvexShape shape,
      int layer,
      int[] ignoreNetNos,
      int clearanceClassIndex,
      Collection<TreeEntry> obstacleEntries) {
    overlappingTreeEntriesWithClearance(
        shape, layer, ignoreNetNos, clearanceClassIndex, obstacleEntries, (Item) null);
  }

  /** Overload of {@link #overlappingTreeEntriesWithClearance} with exactShape copper. */
  public void overlappingTreeEntriesWithClearance(
      ConvexShape shape,
      int layer,
      int[] ignoreNetNos,
      int clearanceClassIndex,
      Collection<TreeEntry> obstacleEntries,
      Shape exactShape) {
    overlappingTreeEntriesWithClearance(
        shape,
        layer,
        ignoreNetNos,
        clearanceClassIndex,
        obstacleEntries,
        null,
        ExactCopper.of(exactShape));
  }

  /**
   * Overload of {@link #overlappingTreeEntriesWithClearance} that filters out items that are not
   * obstacles to {@code obstaclesOf}.
   */
  public void overlappingTreeEntriesWithClearance(
      ConvexShape shape,
      int layer,
      int[] ignoreNetNos,
      int clearanceClassIndex,
      Collection<TreeEntry> obstacleEntries,
      Item obstaclesOf) {
    overlappingTreeEntriesWithClearance(
        shape, layer, ignoreNetNos, clearanceClassIndex, obstacleEntries, obstaclesOf, null);
  }

  /**
   * Overload of {@link #overlappingTreeEntriesWithClearance} with {@code obstaclesOf} and {@code
   * exactQuery}.
   */
  public void overlappingTreeEntriesWithClearance(
      ConvexShape shape,
      int layer,
      int[] ignoreNetNos,
      int clearanceClassIndex,
      Collection<TreeEntry> obstacleEntries,
      Item obstaclesOf,
      ExactCopper exactQuery) {
    Lock lock = readLock();
    lock.lock();
    try {
      if (isClearanceCompensationUsed() && clearanceClassIndex == compensatedClearanceClassNo) {
        overlappingTreeEntriesUnlocked(shape, layer, ignoreNetNos, obstacleEntries, obstaclesOf);
      } else {
        overlappingTreeEntriesWithClearanceUnlocked(
            shape,
            layer,
            ignoreNetNos,
            clearanceClassIndex,
            obstacleEntries,
            obstaclesOf,
            exactQuery);
      }
    } finally {
      lock.unlock();
    }
  }

  private void overlappingTreeEntriesWithClearanceUnlocked(
      ConvexShape shape,
      int layer,
      int[] ignoreNetNos,
      int clearanceClassIndex,
      Collection<TreeEntry> obstacleEntries,
      Item obstaclesOf) {
    overlappingTreeEntriesWithClearanceUnlocked(
        shape, layer, ignoreNetNos, clearanceClassIndex, obstacleEntries, obstaclesOf, null);
  }

  private void overlappingTreeEntriesWithClearanceUnlocked(
      ConvexShape shape,
      int layer,
      int[] ignoreNetNos,
      int clearanceClassIndex,
      Collection<TreeEntry> obstacleEntries,
      Item obstaclesOf,
      ExactCopper exactQuery) {
    if (shape == null) {
      return;
    }
    if (obstacleEntries == null) {
      FRLogger.warn("ShapeSearchTree.overlaps_with_clearance: obstacleEntries is null");
      return;
    }
    if (layer < 0) {
      // Clearance is layer-specific. A negative layer is not a clearance-matrix index.
      for (int currentLayer = 0;
          currentLayer < board.layerStructure.layers.length;
          currentLayer++) {
        overlappingTreeEntriesWithClearanceUnlocked(
            shape,
            currentLayer,
            ignoreNetNos,
            clearanceClassIndex,
            obstacleEntries,
            obstaclesOf,
            exactQuery);
      }
      return;
    }
    ClearanceMatrix clMatrix = board.rules.clearanceMatrix;
    RegularTileShape bounds = shape.boundingShape(boundingDirections);
    if (bounds == null) {
      FRLogger.warn("ShapeSearchTree.overlaps_with_clearance: shape is not bounded");
      bounds = board.getBoundingBox();
    }
    int maxClearance = (int) (1.2 * clMatrix.maxValue(clearanceClassIndex, layer));
    // search with the bounds enlarged by the maximum clearance to
    // get all candidates for overlap
    // a factor less than sqr2 has evtl. be added because
    // enlarging is not symmetric.
    RegularTileShape offsetBounds = (RegularTileShape) bounds.offset(maxClearance);
    List<Leaf> tmpList = QUERY_LEAF_BUFFER.get();
    tmpList.clear();
    // sort the found items by its clearances to clearanceClassIndex on layer layer
    // Entries never compare equal (see EntrySortedByClearance), so sorting a list gives the
    // order a TreeSet would, without its rebalancing on every insertion.
    List<EntrySortedByClearance> sortedItems = new ArrayList<>();
    try {
      // Filter in traversal order, then sort only the kept leaves: the same order as sorting all
      // candidates first, for a fraction of the comparisons. Subtrees without the layer are
      // skipped.
      overlapsUnsortedUnlocked(offsetBounds, layerBit(layer), tmpList);
      int keptCount = 0;
      for (int leafIndex = 0; leafIndex < tmpList.size(); leafIndex++) {
        Leaf currentLeaf = tmpList.get(leafIndex);
        SearchTreeObject currentObject = (SearchTreeObject) currentLeaf.object;
        int shapeIndex = currentLeaf.shapeIndexInObject;
        boolean ignoreItem = layer >= 0 && currentObject.shapeLayer(shapeIndex) != layer;
        if (!ignoreItem) {
          for (int i = 0; i < ignoreNetNos.length; i++) {
            if (!currentObject.isObstacle(ignoreNetNos[i])) {
              ignoreItem = true;
            }
          }
        }
        if (!ignoreItem) {
          if (currentObject instanceof Item currentItem) {
            // Erik Gavriluk (freerouting.net): skip items that are not obstacles to obstaclesOf
            // before sorting candidates and running exact geometric intersections.
            if (obstaclesOf != null
                && (currentItem == obstaclesOf || !currentItem.isObstacle(obstaclesOf))) {
              continue;
            }
            int currentClearance =
                additionalClearance(clearanceClassIndex, currentItem.clearanceClassIndex(), layer);
            sortedItems.add(new EntrySortedByClearance(currentLeaf, currentClearance));
          } else if (obstaclesOf == null
              && currentObject.getTreeShape(this, shapeIndex).intersects(shape)) {
            tmpList.set(keptCount++, currentLeaf);
          }
        }
      }
      // Expansion rooms have no physical clearance class. Preserve their direct overlap
      // semantics even when a mismatched query class needs conservative item checking.
      List<Leaf> keptRooms = tmpList.subList(0, keptCount);
      keptRooms.sort(null);
      for (Leaf currentLeaf : keptRooms) {
        obstacleEntries.add(
            new TreeEntry((SearchTreeObject) currentLeaf.object, currentLeaf.shapeIndexInObject));
      }
    } finally {
      tmpList.clear();
    }
    sortedItems.sort(null);
    boolean exactCopper = board != null && board.rules != null && board.rules.isExactCopper();
    ExactCopper[] queryCopperHolder = new ExactCopper[] {exactQuery};
    boolean[] queryCopperKnownHolder = new boolean[] {exactQuery != null};
    int currentHalfClearance = 0;
    ConvexShape currentOffsetShape = shape;
    IntOctagon currentOffsetOctagon = boundingOctagonOf(currentOffsetShape);
    for (EntrySortedByClearance tmpEntry : sortedItems) {
      int tmpHalfClearance =
          isClearanceCompensationUsed() ? (tmpEntry.clearance + 1) / 2 : tmpEntry.clearance / 2;
      if (tmpHalfClearance != currentHalfClearance) {
        currentHalfClearance = tmpHalfClearance;
        currentOffsetShape = (ConvexShape) shape.enlarge(currentHalfClearance);
        currentOffsetOctagon = boundingOctagonOf(currentOffsetShape);
      }
      TileShape tmpShape =
          tmpEntry.leaf.object.getTreeShape(this, tmpEntry.leaf.shapeIndexInObject);
      if (enlargedSimplexApart(currentOffsetOctagon, tmpShape, currentHalfClearance)) {
        // boundingOctagonsApart below would reject this entry: skip enlarging its shape.
        continue;
      }
      // enlarge both item shapes by the half clearance to create
      // symmetry.
      ConvexShape tmpOffsetShape = (ConvexShape) tmpShape.enlarge(currentHalfClearance);
      if (!boundingOctagonsApart(currentOffsetShape, tmpOffsetShape)
          && currentOffsetShape.intersects(tmpOffsetShape)
          && !(exactCopper
              && copperApart(
                  shape,
                  exactQuery != null,
                  queryCopperHolder,
                  queryCopperKnownHolder,
                  tmpEntry.leaf.object,
                  tmpEntry.leaf.shapeIndexInObject,
                  tmpShape,
                  tmpEntry.clearance))) {
        obstacleEntries.add(new TreeEntry(tmpEntry.leaf.object, tmpEntry.leaf.shapeIndexInObject));
      }
    }
  }

  /**
   * Whether the copper of a clearance query and of a tree entry whose tiles overlap (enlarged by
   * half the clearance each) keep clearance apart all the same.
   */
  public boolean copperApart(
      ConvexShape queryShape,
      boolean queryIsCopper,
      ExactCopper[] queryCopperHolder,
      boolean[] queryCopperKnownHolder,
      Object entryObject,
      int entryIndex,
      TileShape entryTile,
      int clearance) {
    ExactCopper entry =
        entryObject instanceof SearchTreeObject treeObject
            ? exactCopperOf(treeObject, entryIndex)
            : null;
    if (entry == null) {
      if (!queryIsCopper) {
        return false;
      }
      entry = ExactCopper.of(entryTile);
    }
    if (!queryCopperKnownHolder[0]) {
      queryCopperHolder[0] = ExactCopper.of(queryShape);
      queryCopperKnownHolder[0] = true;
    }
    if (entry == null || queryCopperHolder[0] == null) {
      return false;
    }
    return ExactCopper.distance(queryCopperHolder[0], entry) >= Math.max(clearance, 1);
  }

  /**
   * The copper behind the tree shape of a pin or via, grown as its tree shape is (the tree's
   * clearance compensation and the drill's hole envelope); null for other objects, whose tree shape
   * is their copper's own tile.
   */
  public ExactCopper exactCopperOf(SearchTreeObject treeObject, int index) {
    if (!(treeObject instanceof DrillItem drillItem)
        || this.board == null
        || index < 0
        || index >= drillItem.tileShapeCount()) {
      return null;
    }
    TileShape treeShape = drillItem.getTreeShape(this, index);
    DrillItem.ExactCopperEntry[] cache = drillItem.exactCopperCache;
    if (treeShape != null
        && cache != null
        && index < cache.length
        && cache[index] != null
        && cache[index].treeShape == treeShape) {
      return cache[index].copper;
    }
    Shape shape = drillItem.getShape(index);
    if (shape == null) {
      shape = drillHoleObstacle(drillItem);
    }
    ExactCopper result = null;
    if (shape != null) {
      int layer = drillItem.shapeLayer(index);
      int grow =
          this.clearanceCompensationValue(drillItem.clearanceClassIndex(), layer)
              + drillHoleClearanceDelta(drillItem, shape, layer);
      result = ExactCopper.of(shape, grow);
    }
    if (treeShape != null) {
      if (cache == null || cache.length != drillItem.tileShapeCount()) {
        cache = new DrillItem.ExactCopperEntry[drillItem.tileShapeCount()];
        drillItem.exactCopperCache = cache;
      }
      cache[index] = new DrillItem.ExactCopperEntry(treeShape, result);
    }
    return result;
  }

  /**
   * Returns true when the bounding octagons of two shapes, one of them a simplex, share no point,
   * so the shapes share none and the exact test would answer false. The exact simplex test sorts
   * and reduces the half-planes of both shapes; the octagon test is eight comparisons.
   */
  /** The bounding octagon of a tile shape, or null for other shapes and unbounded tiles. */
  private static IntOctagon boundingOctagonOf(ConvexShape shape) {
    return shape instanceof TileShape tile ? tile.boundingOctagon() : null;
  }

  /**
   * Whether {@link #boundingOctagonsApart} is sure to hold between a query tile with bounding
   * octagon {@code queryOctagon} and {@code entryShape} enlarged by {@code halfClearance}, judged
   * without enlarging the entry. A simplex enlarged by d lies inside its bounding octagon offset by
   * d, and the bounding octagon of the enlarged simplex is rounded outwards from its corners by
   * less than one unit; the margin of 2 covers that rounding on the diagonals too.
   */
  static boolean enlargedSimplexApart(
      IntOctagon queryOctagon, TileShape entryShape, int halfClearance) {
    if (queryOctagon == null || !(entryShape instanceof Simplex entrySimplex)) {
      return false;
    }
    IntOctagon entryOctagon = entrySimplex.boundingOctagon();
    return entryOctagon != null
        && !entryOctagon.offset(halfClearance + ENLARGED_OCTAGON_MARGIN).intersects(queryOctagon);
  }

  private static final int ENLARGED_OCTAGON_MARGIN = 2;

  static boolean boundingOctagonsApart(ConvexShape a, ConvexShape b) {
    if (!(a instanceof Simplex) && !(b instanceof Simplex)) {
      return false;
    }
    if (!(a instanceof TileShape tileA) || !(b instanceof TileShape tileB)) {
      return false;
    }
    IntOctagon octagonA = tileA.boundingOctagon();
    IntOctagon octagonB = tileB.boundingOctagon();
    return octagonA != null && octagonB != null && !octagonA.intersects(octagonB);
  }

  /**
   * Returns all objects of class TreeEntry, which overlap with shape on layer layer inclusive
   * clearance. The query must follow the geometry convention documented by the collecting overload.
   * clearanceClassIndex is the index in the clearance matrix, which describes the required
   * clearance restrictions to other items. If layer {@literal <} 0, the layer is ignored.
   */
  public Collection<TreeEntry> overlappingTreeEntriesWithClearance(
      ConvexShape shape, int layer, int[] ignoreNetNos, int clearanceClassIndex) {
    return overlappingTreeEntriesWithClearance(
        shape, layer, ignoreNetNos, clearanceClassIndex, (Item) null);
  }

  /**
   * Returns all objects of class TreeEntry which overlap with shape inclusive clearance and are
   * obstacles to {@code obstaclesOf}.
   */
  public Collection<TreeEntry> overlappingTreeEntriesWithClearance(
      ConvexShape shape, int layer, int[] ignoreNetNos, int clearanceClassIndex, Item obstaclesOf) {
    return overlappingTreeEntriesWithClearance(
        shape, layer, ignoreNetNos, clearanceClassIndex, obstaclesOf, null);
  }

  /**
   * Returns all objects of class TreeEntry which overlap with shape inclusive clearance and are
   * obstacles to {@code obstaclesOf}, measured with {@code exactQuery} copper.
   */
  public Collection<TreeEntry> overlappingTreeEntriesWithClearance(
      ConvexShape shape,
      int layer,
      int[] ignoreNetNos,
      int clearanceClassIndex,
      Item obstaclesOf,
      ExactCopper exactQuery) {
    Collection<TreeEntry> result = new LinkedList<>();
    this.overlappingTreeEntriesWithClearance(
        shape, layer, ignoreNetNos, clearanceClassIndex, result, obstaclesOf, exactQuery);
    return result;
  }

  /**
   * Appends overlapping objects, using the same tree-prepared query geometry as {@link
   * #overlappingTreeEntriesWithClearance(ConvexShape, int, int[], int)}. If layer {@literal <} 0,
   * the layer is ignored.
   */
  public void overlappingObjectsWithClearance(
      ConvexShape shape,
      int layer,
      int[] ignoreNetNos,
      int clearanceClassIndex,
      Set<SearchTreeObject> obstacles) {
    Collection<TreeEntry> treeEntries = new LinkedList<>();
    this.overlappingTreeEntriesWithClearance(
        shape, layer, ignoreNetNos, clearanceClassIndex, treeEntries);
    for (TreeEntry currentEntry : treeEntries) {
      obstacles.add((SearchTreeObject) currentEntry.object);
    }
  }

  /**
   * Appends overlapping board items, using the same tree-prepared query geometry as {@link
   * #overlappingTreeEntriesWithClearance(ConvexShape, int, int[], int)}. Non-item routing rooms are
   * excluded. If layer {@literal <} 0, the layer is ignored.
   */
  public void overlappingObjectsWithClearance(
      ConvexShape shape,
      int layer,
      int[] ignoreNetNos,
      int clearanceClassIndex,
      Collection<Item> obstacles) {
    overlappingObjectsWithClearance(
        shape, layer, ignoreNetNos, clearanceClassIndex, obstacles, null);
  }

  /** Appends overlapping board items with {@code exactShape} copper. */
  public void overlappingObjectsWithClearance(
      ConvexShape shape,
      int layer,
      int[] ignoreNetNos,
      int clearanceClassIndex,
      Collection<Item> obstacles,
      Shape exactShape) {
    Collection<TreeEntry> treeEntries = new LinkedList<>();
    this.overlappingTreeEntriesWithClearance(
        shape, layer, ignoreNetNos, clearanceClassIndex, treeEntries, exactShape);
    for (TreeEntry currentEntry : treeEntries) {
      if (currentEntry.object instanceof Item item) {
        obstacles.add(item);
      }
    }
  }

  /**
   * Returns all items in the tree, which overlap with shape on layer layer inclusive clearance. The
   * query must use the same tree-prepared geometry as the entry-returning overload.
   * clearanceClassIndex is the index in the clearance matrix, which describes the required
   * clearance restrictions to other items. If layer {@literal <} 0, the layer is ignored.
   */
  public Set<Item> overlappingItemsWithClearance(
      ConvexShape shape, int layer, int[] ignoreNetNos, int clearanceClassIndex) {
    return overlappingItemsWithClearance(shape, layer, ignoreNetNos, clearanceClassIndex, null);
  }

  /** Returns all items in the tree with {@code exactShape} copper. */
  public Set<Item> overlappingItemsWithClearance(
      ConvexShape shape, int layer, int[] ignoreNetNos, int clearanceClassIndex, Shape exactShape) {
    Set<Item> result = new TreeSet<>();
    this.overlappingObjectsWithClearance(
        shape, layer, ignoreNetNos, clearanceClassIndex, result, exactShape);
    return result;
  }

  /**
   * Calculates a new incomplete room with a maximal TileShape contained in the shape of room, which
   * may overlap only with items of the input net on the input layer. room.getContainedShape() will
   * be contained in the shape of the result room. If that is not possible, several rooms are
   * returned with shapes, which intersect with room.getContainedShape(). The result room is not yet
   * complete, because its doors are not yet calculated. If ignoreShape != null, objects of type
   * CompleteFreeSpaceExpansionRoom, whose intersection with the shape of room is contained in
   * ignoreShape, are ignored.
   */
  public Collection<IncompleteFreeSpaceExpansionRoom> completeShape(
      IncompleteFreeSpaceExpansionRoom room,
      int netNumber,
      SearchTreeObject ignoreObject,
      TileShape ignoreShape) {
    Lock lock = readLock();
    lock.lock();
    try {
      return completeShapeUnlocked(room, netNumber, ignoreObject, ignoreShape);
    } finally {
      lock.unlock();
    }
  }

  private Collection<IncompleteFreeSpaceExpansionRoom> completeShapeUnlocked(
      IncompleteFreeSpaceExpansionRoom room,
      int netNumber,
      SearchTreeObject ignoreObject,
      TileShape ignoreShape) {
    if (room.getContainedShape() == null) {
      FRLogger.warn("ShapeSearchTree.completeShape: shapeToBeContained != null expected");
      return new LinkedList<>();
    }
    if (this.root == null) {
      return new LinkedList<>();
    }
    TileShape startShape = board.getBoundingBox();
    if (room.getShape() != null) {
      startShape = startShape.intersection(room.getShape());
    }
    RegularTileShape boundingShape = startShape.boundingShape(this.boundingDirections);
    recordQuery(boundingShape, -1L);
    Collection<IncompleteFreeSpaceExpansionRoom> result = new ArrayList<>();
    if (startShape.dimension() == 2) {
      IncompleteFreeSpaceExpansionRoom newRoom =
          new IncompleteFreeSpaceExpansionRoom(
              startShape, room.getLayer(), room.getContainedShape());
      result.add(newRoom);
    }

    // To ensure exact algorithmic parity with v1.9, we need to visit obstacles
    // in a deterministic order. The non-deterministic order of tree traversal
    // causes different room partitioning.
    List<Leaf> overlappingLeaves = new ArrayList<>();
    int roomLayer = room.getLayer();
    ArrayStack<TreeNode> stack = acquireScratchStack();
    long visited = 0;
    try {
      stack.push(this.root);
      TreeNode currentNode;

      while ((currentNode = stack.pop()) != null) {
        ++visited;
        if (currentNode.boundingShape.intersects(boundingShape)) {
          if (currentNode instanceof Leaf leaf) {
            overlappingLeaves.add(leaf);
          } else {
            stack.push(((InnerNode) currentNode).firstChild);
            stack.push(((InnerNode) currentNode).secondChild);
          }
        }
      }
    } finally {
      releaseScratchStack(stack);
      app.freerouting.datastructures.TreeWorkMeter.add(visited);
    }

    // Sort obstacles to ensure deterministic room partitioning.
    // v1.9's "natural" order was based on its tree structure.
    // Sorting with Leaf's natural comparison (which uses item idNo and shapeIndex)
    // provides a stable visit order.
    Collections.sort(overlappingLeaves);

    for (Leaf currentLeaf : overlappingLeaves) {
      SearchTreeObject currentObject = (SearchTreeObject) currentLeaf.object;
      int shapeIndex = currentLeaf.shapeIndexInObject;
      if (currentObject.isTraceObstacle(netNumber)
          && currentObject.shapeLayer(shapeIndex) == roomLayer
          && currentObject != ignoreObject) {

        TileShape currentObjectShape = currentObject.getTreeShape(this, shapeIndex);
        Collection<IncompleteFreeSpaceExpansionRoom> newResult = new ArrayList<>();
        RegularTileShape newBoundingShape = IntOctagon.EMPTY;

        for (IncompleteFreeSpaceExpansionRoom currentIncompleteRoom : result) {
          boolean somethingChanged = false;
          TileShape intersection =
              currentIncompleteRoom.getShape().intersection(currentObjectShape);
          if (intersection.dimension() == 2) {
            boolean ignoreExpansionRoom =
                currentObject instanceof CompleteFreeSpaceExpansionRoom
                    && ignoreShape != null
                    && ignoreShape.contains(intersection);
            if (FRLogger.isTraceEnabled()) {
              FRLogger.trace(
                  "COMPLETE_SHAPE_DECISION"
                      + ", net="
                      + netNumber
                      + ", layer="
                      + roomLayer
                      + ", action="
                      + (ignoreExpansionRoom ? "IGNORE" : "RESTRAIN")
                      + ", obstacle_type="
                      + currentObject.getClass().getSimpleName()
                      + ", obstacle_bounds="
                      + currentObjectShape.boundingBox()
                      + ", overlap_bounds="
                      + intersection.boundingBox()
                      + ", ignore_bounds="
                      + (ignoreShape == null ? "null" : ignoreShape.boundingBox()));
            }

            if (!ignoreExpansionRoom) {
              somethingChanged = true;
              Collection<IncompleteFreeSpaceExpansionRoom> newRooms =
                  restrainShape(currentIncompleteRoom, currentObjectShape);
              newResult.addAll(newRooms);
              // Keep v1.9 semantics: the bounding shape must include all accumulated rooms.
              for (IncompleteFreeSpaceExpansionRoom tmpRoom : newResult) {
                newBoundingShape =
                    newBoundingShape.union(
                        tmpRoom.getShape().boundingShape(this.boundingDirections));
              }
            }
          }
          if (!somethingChanged) {
            newResult.add(currentIncompleteRoom);
            newBoundingShape =
                newBoundingShape.union(
                    currentIncompleteRoom.getShape().boundingShape(this.boundingDirections));
          }
        }
        result = newResult;
        boundingShape = newBoundingShape;
      }
    }
    return divideLargeRoom(result, board.getBoundingBox());
  }

  /**
   * Restrains the shape of incompleteRoom to a TileShape, which does not intersect with the
   * interior of obstacleShape. incompleteRoom.getContainedShape() must be contained in the shape of
   * the result room. If that is not possible, several rooms are returned with shapes, which
   * intersect with incompleteRoom.getContainedShape().
   */
  private Collection<IncompleteFreeSpaceExpansionRoom> restrainShape(
      IncompleteFreeSpaceExpansionRoom incompleteRoom, TileShape obstacleShape) {
    Collection<IncompleteFreeSpaceExpansionRoom> result = new ArrayList<>();
    // Search the edge line of obstacleShape, so that shapeToBeContained
    // are on the right side of this line, and that the line segment
    // intersects with the interior of shape.
    // If there are more than 1 such lines take the line which is
    // furthest away from pointsToBeContained.
    // Then intersect shape with the halfplane defined by the
    // opposite of this line.

    // Always convert to Simplex to match v1.9 semantics - the comment below explains why:
    // "otherwise border_lines of length 0 for octagons may not be handled correctly"
    Simplex obstacleSimplex = obstacleShape.toSimplex();

    TileShape shapeToBeContained = incompleteRoom.getContainedShape();
    if (shapeToBeContained != null) {
      shapeToBeContained =
          shapeToBeContained.toSimplex(); // There may be a performance problem, if a point
      // shape is represented
      // as an octagon
    }
    TileShape roomShape = incompleteRoom.getShape();
    if (shapeToBeContained == null || shapeToBeContained.isEmpty()) {
      FRLogger.trace("ShapeSearchTree.restrain_shape: shapeToBeContained is empty");
      return result;
    }
    int layer = incompleteRoom.getLayer();
    Line cutLine = null;
    double cutLineDistance = -1;

    for (int i = 0; i < obstacleSimplex.borderLineCount(); i++) {
      LineSegment currentLineSegment = new LineSegment(obstacleSimplex, i);
      if (roomShape.isIntersectedInteriorBy(currentLineSegment)) {
        // otherwise currentObject may not touch the intersection
        // of shape with the half_plane defined by the cutLine.
        // That may lead to problems when creating the ExpansionRooms.
        Line currentLine = obstacleSimplex.borderLine(i);

        double currentMinDistance = shapeToBeContained.distanceToTheLeft(currentLine);

        if (currentMinDistance > cutLineDistance) {
          cutLineDistance = currentMinDistance;
          cutLine = currentLine.opposite();
        }
      }
    }

    if (cutLine != null) {
      TileShape resultPiece = TileShape.getInstance(cutLine);
      if (roomShape != null) {
        resultPiece = roomShape.intersection(resultPiece);
      }
      if (resultPiece.dimension() >= 2) {
        result.add(new IncompleteFreeSpaceExpansionRoom(resultPiece, layer, shapeToBeContained));
      }
    } else {
      // There is no cut line, so that all shapeToBeContained is
      // completely on the right side of that line. Search a cut line, so that
      // at least part of shapeToBeContained is on the right side.
      if (shapeToBeContained.dimension() < 1) {
        // There is already a completed expansion room around shapeToBeContained.
        return result;
      }

      for (int i = 0; i < obstacleSimplex.borderLineCount(); i++) {
        LineSegment currentLineSegment = new LineSegment(obstacleSimplex, i);
        if (roomShape.isIntersectedInteriorBy(currentLineSegment)) {
          Line currentLine = obstacleSimplex.borderLine(i);
          if (shapeToBeContained.sideOf(currentLine) == Side.COLLINEAR) {
            // currentLine intersects with the interior of shapeToBeContained
            cutLine = currentLine.opposite();
            break;
          }
        }
      }

      if (cutLine == null) {
        // cut line not found, parts or the whole of shape may be already
        // occupied from somewhere else.
        return result;
      }
      // Calculate the new shape to be contained in the result shape.
      TileShape cutHalfPlane = TileShape.getInstance(cutLine);
      TileShape newShapeToBeContained = shapeToBeContained.intersection(cutHalfPlane);

      TileShape resultPiece;
      if (roomShape == null) {
        resultPiece = cutHalfPlane;
      } else {
        resultPiece = roomShape.intersection(cutHalfPlane);
      }
      if (resultPiece.dimension() >= 2) {
        result.add(new IncompleteFreeSpaceExpansionRoom(resultPiece, layer, newShapeToBeContained));
      }
      TileShape oppositeHalfPlane = TileShape.getInstance(cutLine.opposite());
      TileShape restPiece;
      if (roomShape == null) {
        restPiece = oppositeHalfPlane;
      } else {
        restPiece = roomShape.intersection(oppositeHalfPlane);
      }
      if (restPiece.dimension() >= 2) {
        TileShape restShapeToBeContained = shapeToBeContained.intersection(oppositeHalfPlane);
        IncompleteFreeSpaceExpansionRoom restIncompleteRoom =
            new IncompleteFreeSpaceExpansionRoom(restPiece, layer, restShapeToBeContained);
        result.addAll(restrainShape(restIncompleteRoom, obstacleShape));
      }
    }
    return result;
  }

  /**
   * Reduces the first or last shape of trace at a tie pin, so that the autorouter algorithm can
   * find a connection for a different net.
   */
  public void reduceTraceShapeAtTiePin(Pin tiePin, PolylineTrace trace) {
    Lock lock = writeLock();
    lock.lock();
    try {
      reduceTraceShapeAtTiePinUnlocked(tiePin, trace);
    } finally {
      lock.unlock();
    }
  }

  private void reduceTraceShapeAtTiePinUnlocked(Pin tiePin, PolylineTrace trace) {
    TileShape pinShape = tiePin.getTreeShapeOnLayer(this, trace.getLayer());
    FloatPoint compareCorner;
    int traceShapeNo;
    if (trace.firstCorner().equals(tiePin.getCenter())) {
      traceShapeNo = 0;
      compareCorner = trace.polyline().cornerApprox(1);

    } else if (trace.lastCorner().equals(tiePin.getCenter())) {
      traceShapeNo = trace.cornerCount() - 2;
      compareCorner = trace.polyline().cornerApprox(trace.cornerCount() - 2);
    } else {
      return;
    }
    TileShape traceShape = trace.getTreeShape(this, traceShapeNo);
    TileShape intersection = traceShape.intersection(pinShape);
    if (intersection.dimension() < 2) {
      return;
    }
    TileShape[] shapePieces = traceShape.cutout(pinShape);
    TileShape newTraceShape = Simplex.EMPTY;
    for (int i = 0; i < shapePieces.length; i++) {
      if (shapePieces[i].dimension() == 2) {
        if (newTraceShape == Simplex.EMPTY || shapePieces[i].contains(compareCorner)) {
          newTraceShape = shapePieces[i];
        }
      }
    }
    changeItemShape(trace, traceShapeNo, newTraceShape);
  }

  /**
   * Changes the shape with index shapeIndex of this item to newShape and updates the entry in the
   * tree.
   */
  public void changeItemShape(Item item, int shapeIndex, TileShape newShape) {
    Lock lock = writeLock();
    lock.lock();
    try {
      changeItemShapeUnlocked(item, shapeIndex, newShape);
    } finally {
      lock.unlock();
    }
  }

  private void changeItemShapeUnlocked(Item item, int shapeIndex, TileShape newShape) {
    Leaf[] oldEntries = item.getSearchTreeEntries(this);
    Leaf[] newLeafArr = new Leaf[oldEntries.length];
    TileShape[] newPrecalculatedTreeShapes = new TileShape[oldEntries.length];
    removeLeaf(oldEntries[shapeIndex]);
    for (int i = 0; i < newPrecalculatedTreeShapes.length; i++) {
      if (i == shapeIndex) {
        newPrecalculatedTreeShapes[i] = newShape;

      } else {
        newPrecalculatedTreeShapes[i] = item.getTreeShape(this, i);
        newLeafArr[i] = oldEntries[i];
      }
    }
    item.setPrecalculatedTreeShapes(newPrecalculatedTreeShapes, this);
    newLeafArr[shapeIndex] = insert(item, shapeIndex);
    item.setSearchTreeEntries(newLeafArr, this);
  }

  public TileShape[] calculateTreeShapes(DrillItem drillItem) {
    if (this.board == null) {
      return new TileShape[0];
    }
    TileShape[] result = new TileShape[drillItem.tileShapeCount()];
    for (int i = 0; i < result.length; i++) {
      result[i] = drillTreeShape(drillItem, i, true);
    }
    return result;
  }

  public TileShape[] calculateTreeShapes(ObstacleArea obstacleArea) {
    if (this.board == null) {
      return new TileShape[0];
    }
    TileShape[] convexShapes = obstacleArea.splitToConvex();
    if (convexShapes == null) {
      return new TileShape[0];
    }
    double maxTreeShapeWidth = 50000;
    if (this.board.communication.hostCadExists()) {
      maxTreeShapeWidth =
          Math.min(500 * this.board.communication.getResolution(Unit.MIL), maxTreeShapeWidth);
    }

    // Routing and DRC queries stay near the board outline, so sections far outside it are left
    // out: an obstacle much larger than the board (keepout circles of 500 mm on Issue208) was
    // otherwise cut into hundreds of thousands of tree shapes, which took minutes to build and
    // could not be interrupted by a job timeout.
    IntBox keepRegion = null;
    BoardOutline outline = this.board.getOutline();
    if (outline != null) {
      IntBox outlineBox = outline.boundingBox();
      if (outlineBox != null && !outlineBox.isEmpty()) {
        keepRegion = outlineBox.offset(4 * maxTreeShapeWidth);
      }
    }

    Collection<TileShape> treeShapeList = new LinkedList<>();
    for (int i = 0; i < convexShapes.length; i++) {
      TileShape currentConvexShape = convexShapes[i];
      int offsetWidth =
          this.clearanceCompensationValue(
              obstacleArea.clearanceClassIndex(), obstacleArea.getLayer());
      currentConvexShape = (TileShape) currentConvexShape.enlarge(offsetWidth);
      TileShape[] currentTreeShapes =
          currentConvexShape.divideIntoSections(maxTreeShapeWidth, keepRegion);
      treeShapeList.addAll(Arrays.asList(currentTreeShapes));
    }
    TileShape[] obstacleResult = new TileShape[treeShapeList.size()];
    Iterator<TileShape> it = treeShapeList.iterator();
    for (int i = 0; i < obstacleResult.length; i++) {
      obstacleResult[i] = it.next();
    }
    return obstacleResult;
  }

  public TileShape[] calculateTreeShapes(BoardOutline boardOutline) {
    if (this.board == null) {
      return new TileShape[0];
    }
    TileShape[] result;
    if (boardOutline.keepoutOutsideOutlineGenerated()) {
      TileShape[] convexShapes = boardOutline.getKeepoutTiles();
      if (convexShapes == null) {
        return new TileShape[0];
      }
      Collection<TileShape> treeShapeList = new LinkedList<>();
      for (int layerIndex = 0; layerIndex < this.board.layerStructure.layers.length; layerIndex++) {
        for (int i = 0; i < convexShapes.length; i++) {
          TileShape currentConvexShape = convexShapes[i];
          int offsetWidth =
              this.clearanceCompensationValue(boardOutline.clearanceClassIndex(), layerIndex);
          currentConvexShape = (TileShape) currentConvexShape.enlarge(offsetWidth);
          treeShapeList.add(currentConvexShape);
        }
      }
      result = new TileShape[treeShapeList.size()];
      Iterator<TileShape> it = treeShapeList.iterator();
      for (int i = 0; i < result.length; i++) {
        result[i] = it.next();
      }
    } else {
      // Only the line shapes of the outline are inserted as obstacles into the tree, oblique
      // lines in several slices (see BoardOutline.lineSlices).
      int lineCount = boardOutline.lineCount();
      result = new TileShape[boardOutline.tileShapeCount()];
      int halfWidth = boardOutline.getHalfWidth();
      int currentNo = 0;
      for (int layerIndex = 0; layerIndex < this.board.layerStructure.layers.length; layerIndex++) {
        int cmpValue =
            this.clearanceCompensationValue(boardOutline.clearanceClassIndex(), layerIndex);
        for (int lineIndex = 0; lineIndex < lineCount; lineIndex++) {
          TileShape lineShape = boardOutline.lineShape(lineIndex, halfWidth + cmpValue);
          for (TileShape slice : lineShape.splitIntoSlices(boardOutline.lineSlices(lineIndex))) {
            result[currentNo] = slice;
            ++currentNo;
          }
        }
      }
    }
    return result;
  }

  public TileShape[] calculateTreeShapes(PolylineTrace trace) {
    if (this.board == null) {
      return new TileShape[0];
    }
    int offsetWidth =
        trace.getHalfWidth()
            + this.clearanceCompensationValue(trace.clearanceClassIndex(), trace.getLayer());
    TileShape[] result = new TileShape[trace.tileShapeCount()];
    for (int i = 0; i < result.length; i++) {
      result[i] = this.offsetShape(trace.polyline(), offsetWidth, i);
    }
    return result;
  }

  /**
   * The tree shape of shape {@code index} of a drill item without the drill-hole clearance
   * inflation: its pad, or the bare hole on a layer without a pad, as this tree bounds it. Valid
   * for this class's own trees; the 45- and 90-degree trees bound shapes differently.
   */
  public TileShape drillCopperTreeShape(DrillItem drillItem, int index) {
    return drillTreeShape(drillItem, index, false);
  }

  private TileShape drillTreeShape(DrillItem drillItem, int index, boolean withHoleClearance) {
    Shape currentShape = drillShape(drillItem, index);
    if (currentShape == null) {
      return null;
    }
    TileShape currentTileShape;
    if (this.board.rules.getTraceAngleRestriction() == AngleRestriction.NINETY_DEGREE) {
      currentTileShape = currentShape.boundingBox();
    } else if (this.board.rules.getTraceAngleRestriction() == AngleRestriction.FORTYFIVE_DEGREE) {
      currentTileShape = currentShape.boundingOctagon();
    } else {
      currentTileShape = currentShape.boundingTile();
    }
    int offsetWidth =
        this.clearanceCompensationValue(
            drillItem.clearanceClassIndex(), drillItem.shapeLayer(index));
    if (withHoleClearance) {
      offsetWidth += drillHoleClearanceDelta(drillItem, currentShape, drillItem.shapeLayer(index));
    }
    if (currentTileShape == null) {
      FRLogger.warn("ShapeSearchTree.calculate_tree_shapes: shape is null");
      return null;
    }
    return (TileShape) currentTileShape.enlarge(offsetWidth);
  }

  /** The pad shape {@code index} of a drill item, or its hole on a layer without a pad. */
  private Shape drillShape(DrillItem drillItem, int index) {
    Shape shape = drillItem.getShape(index);
    return shape != null ? shape : drillHoleObstacle(drillItem);
  }

  /**
   * The distance that other copper must keep from shape {@code index} of a drill item (its pad, or
   * the hole on a layer without a pad) to stay the hole clearance away from the drill hole: the
   * drill radius plus the hole clearance minus the radius of the copper around the hole. 0 without
   * a hole-clearance rule or a known drill.
   */
  public double drillHoleClearance(DrillItem drillItem, int index) {
    double copperRadius =
        holeCopperRadius(drillItem, drillShape(drillItem, index), drillItem.shapeLayer(index));
    if (Double.isNaN(copperRadius)) {
      return 0;
    }
    return drillItem.getPadstack().getDrillRadius()
        + this.board.rules.getHoleClearance()
        - copperRadius;
  }

  /**
   * Synthesized obstacle for copper layers where a drilled item has NO pad shape: the drill hole
   * still passes through (e.g. a through-via with unused inner layers), so other-net copper on
   * those layers must keep hole clearance from it. Returns null when the hole-clearance rule is
   * disabled or no drill radius is known.
   */
  protected Shape drillHoleObstacle(DrillItem drillItem) {
    if (this.board == null
        || this.board.rules == null
        || this.board.rules.getHoleClearance() <= 0
        || drillItem.getPadstack() == null) {
      return null;
    }
    double drillRadius = drillItem.getPadstack().getDrillRadius();
    if (drillRadius <= 0) {
      return null;
    }
    Point center = drillItem.getCenter();
    if (!(center instanceof IntPoint)) {
      center = center.toFloat().round();
    }
    return new Circle((IntPoint) center, (int) Math.ceil(drillRadius));
  }

  /**
   * Extra obstacle inflation so that copper of other nets stays holeClearance away from this item's
   * drill hole (not just its copper pad). Applies to every drilled item — vias, PTH pins and
   * hole-only (NPTH) padstacks alike; returns 0 when the hole-clearance rule is disabled.
   */
  public int drillHoleClearanceDelta(DrillItem drillItem, Shape shape, int layer) {
    double copperRadius = holeCopperRadius(drillItem, shape, layer);
    if (Double.isNaN(copperRadius)) {
      return 0;
    }
    int holeClearance = this.board.rules.getHoleClearance();
    double drillRadius = drillItem.getPadstack().getDrillRadius();
    int clearanceClass =
        this.compensatedClearanceClassNo > 0
            ? this.compensatedClearanceClassNo
            : BoardRules.defaultClearanceClass();
    int copperClearance =
        this.board.rules.clearanceMatrix.getValue(
            drillItem.clearanceClassIndex(), clearanceClass, layer, false);
    return Math.max(
        0,
        (int)
            Math.ceil(
                drillRadius
                    + holeClearance
                    + DRILL_HOLE_CLEARANCE_MARGIN
                    - copperRadius
                    - copperClearance));
  }

  /**
   * The radius of the copper around the drill hole of a drill item's shape on a layer (the drill
   * radius for a bare hole), or NaN without a hole-clearance rule or a known drill.
   */
  private double holeCopperRadius(DrillItem drillItem, Shape shape, int layer) {
    if (this.board == null || this.board.rules == null) {
      return Double.NaN;
    }
    int holeClearance = this.board.rules.getHoleClearance();
    if (holeClearance <= 0 || shape == null || drillItem.getPadstack() == null) {
      return Double.NaN;
    }
    double drillRadius = drillItem.getPadstack().getDrillRadius();
    if (drillRadius <= 0) {
      return Double.NaN;
    }
    if (drillItem.getPadstack().holeOnly) {
      return drillRadius;
    }
    double copperRadius = shape.borderDistance(drillItem.getCenter().toFloat());
    if (copperRadius <= 0) {
      Shape padShape = drillItem.getPadstack().getShape(layer);
      copperRadius = padShape == null ? drillRadius : padShape.borderDistance(FloatPoint.ZERO);
    }
    return copperRadius;
  }

  /**
   * Used for creating the shapes of a polyline_trace for this tree. Overwritten in derived classes.
   */
  TileShape offsetShape(Polyline polyline, int halfWidth, int no) {
    return polyline.offsetShape(halfWidth, no);
  }

  /**
   * Used for creating the shapes of a polyline_trace for this tree. Overwritten in derived classes.
   */
  public TileShape[] offsetShapes(Polyline polyline, int halfWidth, int fromNo, int toNo) {
    return polyline.offsetShapes(halfWidth, fromNo, toNo);
  }

  /**
   * Makes sure that on each layer there will be more than 1 IncompleteFreeSpaceExpansionRoom, even
   * if there are no objects on the layer. Otherwise, the maze search algorithm gets problems with
   * vias.
   */
  protected Collection<IncompleteFreeSpaceExpansionRoom> divideLargeRoom(
      Collection<IncompleteFreeSpaceExpansionRoom> roomList, IntBox boardBoundingBox) {
    if (roomList.size() != 1) {
      return roomList;
    }
    IncompleteFreeSpaceExpansionRoom currentRoom = roomList.iterator().next();
    IntBox roomBoundingBox = currentRoom.getShape().boundingBox();
    if (2 * roomBoundingBox.height() <= boardBoundingBox.height()
        || 2 * roomBoundingBox.width() <= boardBoundingBox.width()) {
      return roomList;
    }
    double maxSectionWidth = 0.5 * Math.max(boardBoundingBox.height(), boardBoundingBox.width());
    TileShape[] sectionArr = currentRoom.getShape().divideIntoSections(maxSectionWidth);
    Collection<IncompleteFreeSpaceExpansionRoom> result = new LinkedList<>();
    for (TileShape currentSection : sectionArr) {
      TileShape currentShapeToBeContained =
          currentSection.intersection(currentRoom.getContainedShape());
      IncompleteFreeSpaceExpansionRoom currentSectionRoom =
          new IncompleteFreeSpaceExpansionRoom(
              currentSection, currentRoom.getLayer(), currentShapeToBeContained);
      result.add(currentSectionRoom);
    }
    return result;
  }

  public boolean validateEntries(Item item) {
    Lock lock = readLock();
    lock.lock();
    try {
      Leaf[] currentTreeEntries = item.getSearchTreeEntries(this);
      if (currentTreeEntries == null) {
        return false;
      }
      for (int i = 0; i < currentTreeEntries.length; i++) {
        Leaf currentLeaf = currentTreeEntries[i];
        if (currentLeaf == null || currentLeaf.shapeIndexInObject != i) {
          FRLogger.warn("tree entry inconsistent for Item");
          return false;
        }
      }
      return true;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Created for sorting Items according to their clearance to clearanceClassIndex on layer layer.
   */
  private static class EntrySortedByClearance implements Comparable<EntrySortedByClearance> {

    Leaf leaf;
    int clearance;

    EntrySortedByClearance(Leaf leaf, int clearance) {
      this.leaf = leaf;
      this.clearance = clearance;
    }

    /**
     * Orders by clearance, then in leaf order. Leaves of items never compare equal, so no entry is
     * dropped, and the order does not depend on the order of insertion.
     */
    @Override
    public int compareTo(EntrySortedByClearance other) {
      if (clearance != other.clearance) {
        return Signum.asInt(clearance - other.clearance);
      }
      return leaf.compareTo(other.leaf);
    }
  }
}
