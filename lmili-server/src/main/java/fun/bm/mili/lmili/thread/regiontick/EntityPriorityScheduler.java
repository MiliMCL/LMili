package fun.bm.mili.lmili.thread.regiontick;

import io.papermc.paper.threadedregions.RegionizedWorldData;
import it.unimi.dsi.fastutil.ints.IntArrays;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.util.List;

/**
 * 实体 tick 优先级调度器 —— 按"到最近玩家距离"分桶的玩家体验导向调度。
 *
 * <p><b>核心思想</b>：玩家附近的实体应该<b>先 tick</b>（反应快、体验好），
 * 远处的实体<b>后 tick</b> 或 <b>skip 本 tick</b>（性能减压 + 远处玩家感知不到延迟）。
 *
 * <p><b>算法</b>：
 * <ol>
 *   <li>每 {@code EntityTickPerformanceConfig.tickPriorityRecalcIntervalTicks} ticks 重算一次</li>
 *   <li>重算：对每个 ticking entity 计算到最近玩家的距离平方，按"距离桶"分桶</li>
 *   <li>桶内 stable sort（保持原 entityTickList 顺序，避免同距离实体跳序影响 findClosest 等 AI）</li>
 *   <li>跨桶按距离升序拼接：玩家附近先 tick → 远处后 tick → 超 {@code maxDistanceChunks} skip</li>
 *   <li>其他 tick 用上次缓存的距离排序（玩家位置未大变），
 *   但新出现的 ticking 实体增量并入缓存（按自身距离桶归并，
 *   copy-on-write 发布），不等下次重算才开始 tick</li>
 * </ol>
 *
 * <p><b>与现代 Tick 系统其他层的协作</b>：
 * <ul>
 *   <li>Kaiiju：仍按"类型 limit" 降频分片，但本调度让 limit 优先消耗在<b>最近的</b>该类型实体</li>
 *   <li>时间/shard 预算：仍生效（迭代器中途 throw 跳出）</li>
 *   <li>远处 skip：超 {@code maxDistanceChunks} 的实体不入本 tick 迭代器（不入 Kaiiju 计数），
 *   节省带宽但 Kaiiju 窗口计数变少（这正是降频的精确含义）</li>
 * </ul>
 *
 * <p><b>复杂度</b>：
 * <ul>
 *   <li>重算：O(entities × players) 距离平方 + O(entities) 桶分桶 + O(entities × log(entities))
 *   桶内稳定排序</li>
 *   <li>其他 tick：O(entities) 直接返回缓存迭代器</li>
 *   <li>重算频率默认 20 ticks（1 秒）平衡精度与性能</li>
 * </ul>
 *
 * <p><b>线程</b>：所有方法必须在 region tick 线程上调用（regionizedWorldData 是线程本地的）。
 */
public final class EntityPriorityScheduler {

    /** tick 间隔（用 {@code regionTickCounter++} 触发重算判断） */
    private final long regionId;
    private final RegionizedWorldData regionizedWorldData;

    /** 上次重算时的 tick 计数器 */
    private long lastRecalcTickCounter = -1L;

    /**
     * 按优先级排序的 ticking entity 列表（玩家近 →远 → skip 候选）。
     *
     * <p>发布语义 copy-on-write：重算与增量追加都构建<b>新数组</b>
     * 再赋值本字段，从不原地修改已发布数组。并行分类在 tick
     * 线程读本数组、worker 读由其派生的 cell 列表；即使有
     * 并发读者持有旧数组引用，看到的也是完整旧快照，不会
     * 看到半插入状态。volatile 保证新数组引用对其他线程
     * 可见（正常路径只在 region tick 线程读写）。</p>
     */
    private volatile Entity[] sortedTicking = new Entity[0];

    /** 与 {@link #sortedTicking} 同序的距离桶（增量插入定位用，随 COW 一起发布） */
    private int[] sortedBuckets = new int[0];

    /** sortedTicking 中"超 maxDistanceChunks 的实体数量"（跳过的实体总数，本 tick 不迭代） */
    private int skippedCount = 0;

    // ---- 增量追加：新实体不等重算间隔 ----
    /**
     * 上次重算/增量扫描时已知的 ticking 实体 identity 集
     * （含超远 skip 的）。重算时重建、增量扫描时追加；
     * 已移除实体留在集内直到下次重算（≤重算间隔），防止
     * 同一实体对象被重复追加。只在 region tick 线程访问。
     */
    private final java.util.Set<Entity> knownEntities =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** 增量扫描收集的新实体（复用缓冲，tick 线程独占） */
    private final java.util.List<Entity> pendingNew = new java.util.ArrayList<>();
    /** 上次扫描时的 region 实体总数（增量扫描触发判据之一） */
    private int lastSeenEntityCount = -1;
    /** 增量扫描 consumer（字段复用，避免每 tick 分配捕获 lambda） */
    private final java.util.function.Consumer<Entity> incrementalScan = entity -> {
        if (!knownEntities.contains(entity)) {
            pendingNew.add(entity);
        }
    };

    /** 玩家位置缓存（用于判断是否需要重算 —— 玩家位置变化超过 1 chunk 就触发）。
     * perf round5: per-player positions keyed by entity id. The old
     * single-position cache compared every player against player[0]'s
     * last position, so with players spread out (the normal case) the
     * movement check fired every tick and recompute ran constantly. */
    private final java.util.Map<Integer, double[]> lastRecalcPlayerPos =
            new java.util.HashMap<>();
    private boolean hasLastRecalcPlayerPos = false;

    /** 桶数量（从 config 读取，写入构造以避免反复读 static field） */
    private final int buckets;
    /** 最远距离 chunk 数（超此距离 skip） */
    private final int maxDistanceChunks;

    // ---- 修复：缓存数组，避免每次重算都创建新数组，减少 GC 压力 ----
    /** 缓存的 ticking entities 缓冲区（按需扩容） */
    private Entity[] tickingBuffer = new Entity[256];
    /** 缓存的桶索引缓冲区 */
    private int[] bucketsIdxBuffer = new int[256];
    /** 缓存的排序索引缓冲区 */
    private int[] permBuffer = new int[256];
    /** 重算时玩家空间网格（复用 map 与各 cell 列表，避免每重算分配） */
    private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<java.util.List<ServerPlayer>>
            playerGrid = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    /** 增量追加的中间缓冲（复用；最终 merged 数组 COW 发布不复用） */
    private Entity[] freshBuffer = new Entity[16];
    private int[] freshBucketsBuffer = new int[16];
    private int[] freshOrderBuffer = new int[16];
    /** 重算时本轮玩家 id 缓冲（复用，清退离场玩家用） */
    private int[] playerIdsBuffer = new int[16];
    /** 重算收集计数（collectTicking 字段 consumer 写，避免每重算分配捕获 lambda） */
    private int collectCount;
    private final java.util.function.Consumer<Entity> collectTicking = entity -> {
        if (this.collectCount < this.tickingBuffer.length) {
            this.tickingBuffer[this.collectCount++] = entity;
        }
    };
    /** 桶序 comparator（字段复用，读当前缓冲字段） */
    private final it.unimi.dsi.fastutil.ints.IntComparator freshBucketOrder =
            (a, b) -> Integer.compare(this.freshBucketsBuffer[a], this.freshBucketsBuffer[b]);
    private final it.unimi.dsi.fastutil.ints.IntComparator bucketOrder =
            (a, b) -> Integer.compare(this.bucketsIdxBuffer[a], this.bucketsIdxBuffer[b]);

    public EntityPriorityScheduler(final long regionId, final RegionizedWorldData regionizedWorldData,
                                   final int buckets, final int maxDistanceChunks) {
        this.regionId = regionId;
        this.regionizedWorldData = regionizedWorldData;
        this.buckets = buckets;
        this.maxDistanceChunks = maxDistanceChunks;
    }

    /**
     * 确保缓冲区容量足够，避免频繁扩容。
     */
    private void ensureBufferCapacity(int requiredSize) {
        if (tickingBuffer.length < requiredSize) {
            int newSize = Math.max(requiredSize, tickingBuffer.length * 3 / 2);
            tickingBuffer = new Entity[newSize];
            bucketsIdxBuffer = new int[newSize];
            permBuffer = new int[newSize];
        }
    }

    /**
     * 获取当前 tick 的 ticking entities（按优先级排序），可迭代一次。
     *
     * <p>如果距上次重算 ≥ {@code recalcInterval} ticks 或玩家位置变化 > 1 chunk，触发重算。
     * 否则返回缓存的排序数组。
     *
     * @param tickCounter          当前 region tick 计数（递增）
     * @param recalcIntervalTicks  重算间隔（ticks）
     * @return 排序后的 ticking entities 数组（长度可能 = 实际 ticking 数 - skip 数）
     */
    public Entity[] getSortedTicking(final long tickCounter, final int recalcIntervalTicks) {
        // 触发重算的条件：从未重算过 / 距上次重算 ≥ interval / 玩家移动超过 1 chunk
        if (this.lastRecalcTickCounter < 0L
            || tickCounter - this.lastRecalcTickCounter >= recalcIntervalTicks
            || shouldRecalcDueToPlayerMovement()) {
            recompute(tickCounter);
            this.lastRecalcTickCounter = tickCounter;
            this.hasLastRecalcPlayerPos = true;
        } else {
            // 增量追加：重算间隔内新出现的 ticking 实体（生成/
            // 加载/跨 region 进入）当 tick 就并入缓存数组，
            // 不等下次重算（默认 20 tick）才开始 tick。
            appendNewEntities();
        }
        return this.sortedTicking;
    }

    /** 本 tick 被 skip（超过 maxDistanceChunks）的实体数。 */
    public int getSkippedCount() {
        return this.skippedCount;
    }

    /**
     * 增量追加新 ticking 实体到缓存排序数组（不做全量重算）。
     *
     * <p>触发：已知集 ≤512 时每 tick 扫描（小 region 扫描
     * 成本远低于一次实体 tick 的总和，且覆盖「实体总数不变
     * 但 ticking 集变化」）；大 region 只在 region 实体总数
     * 变化时扫描（生成/加载/跨区都会改总数；总数不变的
     * ticking 集变化最迟下次重算、≤重算间隔修正）。扫描是
     * identity 集查找 O(ticking 数)，只收集未知实体。</p>
     *
     * <p>新实体只算自己的距离桶（对玩家线性扫描，新实体数
     * 通常个位数；玩家数大且新实体多时成本 O(新×玩家)，
     * 上界仍远低于全量重算的 O(全部×玩家网格)）。超远者
     * 计入 skipped、其余按桶序与现有数组归并（同桶排在
     * 已有实体之后，保持稳定序）。发布走 copy-on-write：
     * 构建新数组后整体替换 {@link #sortedTicking} /
     * {@link #sortedBuckets}，已发布旧数组不被修改，并行
     * 分类/worker 持有的旧引用看到完整旧快照。</p>
     *
     * <p>不处理：已 skip 实体移近、已排序实体移远、已移除
     * 实体的剔除 —— 仍由周期重算修正（与改前语义一致，
     * tickAction 对已移除实体有 isRemoved 检查）。</p>
     */
    private void appendNewEntities() {
        final int entityCount = this.regionizedWorldData.getEntityCount();
        if (this.knownEntities.size() > 512 && entityCount == this.lastSeenEntityCount) {
            return;
        }
        this.lastSeenEntityCount = entityCount;
        this.pendingNew.clear();
        this.regionizedWorldData.forEachTickingEntity(this.incrementalScan);
        if (this.pendingNew.isEmpty()) {
            return;
        }
        final List<ServerPlayer> players = this.regionizedWorldData.getLocalPlayers();
        final int newCount = this.pendingNew.size();
        if (this.freshBuffer.length < newCount) {
            final int grown = Math.max(newCount, this.freshBuffer.length * 3 / 2);
            this.freshBuffer = new Entity[grown];
            this.freshBucketsBuffer = new int[grown];
            this.freshOrderBuffer = new int[grown];
        }
        final Entity[] fresh = this.freshBuffer;
        final int[] freshBuckets = this.freshBucketsBuffer;
        int freshKeep = 0;
        for (int i = 0; i < newCount; i++) {
            final Entity entity = this.pendingNew.get(i);
            // 无论 keep/skip 都记入已知集，避免每 tick 重复扫描判定
            this.knownEntities.add(entity);
            final int bucket = bucketFor(entity, players);
            if (bucket >= this.buckets) {
                this.skippedCount++;
            } else {
                fresh[freshKeep] = entity;
                freshBuckets[freshKeep] = bucket;
                freshKeep++;
            }
        }
        this.pendingNew.clear();
        if (freshKeep == 0) {
            return;
        }
        // 新实体按桶稳定排序后与现有数组归并（两边均按桶升序）
        final int[] order = this.freshOrderBuffer;
        for (int i = 0; i < freshKeep; i++) order[i] = i;
        IntArrays.stableSort(order, 0, freshKeep, this.freshBucketOrder);
        final Entity[] old = this.sortedTicking;
        final int[] oldBuckets = this.sortedBuckets;
        final Entity[] merged = new Entity[old.length + freshKeep];
        final int[] mergedBuckets = new int[old.length + freshKeep];
        int oi = 0;
        int fi = 0;
        int mi = 0;
        while (oi < old.length && fi < freshKeep) {
            if (oldBuckets[oi] <= freshBuckets[order[fi]]) {
                merged[mi] = old[oi];
                mergedBuckets[mi] = oldBuckets[oi];
                oi++;
            } else {
                merged[mi] = fresh[order[fi]];
                mergedBuckets[mi] = freshBuckets[order[fi]];
                fi++;
            }
            mi++;
        }
        while (oi < old.length) {
            merged[mi] = old[oi];
            mergedBuckets[mi] = oldBuckets[oi];
            oi++;
            mi++;
        }
        while (fi < freshKeep) {
            merged[mi] = fresh[order[fi]];
            mergedBuckets[mi] = freshBuckets[order[fi]];
            fi++;
            mi++;
        }
        // COW 发布：先桶后数组，读者以 sortedTicking 为准
        this.sortedBuckets = mergedBuckets;
        this.sortedTicking = merged;
        // 复用缓冲不保留实体引用（merged 已持有自己的引用）
        java.util.Arrays.fill(fresh, 0, freshKeep, null);
    }

    /** 单实体距离桶（增量路径；与 recompute 的分桶口径一致）。 */
    private int bucketFor(final Entity entity, final List<ServerPlayer> players) {
        if (players.isEmpty()) {
            return this.buckets; // 无玩家视为超远（同 recompute 安全策略）
        }
        final double maxDist = this.maxDistanceChunks * 16.0;
        final double maxDistSq = maxDist * maxDist;
        double min = Double.MAX_VALUE;
        for (final ServerPlayer player : players) {
            final double d = entity.distanceToSqr(player);
            if (d < min) {
                min = d;
                if (min < maxDistSq / this.buckets) {
                    break; // 已落入最近桶，无需更精确（同 recompute 提前退出）
                }
            }
        }
        if (min >= maxDistSq) {
            return this.buckets;
        }
        return Math.min(this.buckets - 1, (int) (min / maxDistSq * this.buckets));
    }

    private boolean shouldRecalcDueToPlayerMovement() {
        if (!this.hasLastRecalcPlayerPos) {
            return true;
        }
        final List<ServerPlayer> players = this.regionizedWorldData.getLocalPlayers();
        if (players.isEmpty()) {
            return false;
        }
        if (players.size() != this.lastRecalcPlayerPos.size()) {
            return true;
        }
        for (final ServerPlayer p : players) {
            final double[] last = this.lastRecalcPlayerPos.get(p.getId());
            if (last == null) {
                return true;
            }
            final double dx = p.getX() - last[0];
            final double dy = p.getY() - last[1];
            final double dz = p.getZ() - last[2];
            if (dx * dx + dy * dy + dz * dz > 16.0 * 16.0) {
                return true;
            }
        }
        return false;
    }

    private void recompute(final long tickCounter) {
        // 用 forEachTickingEntity 收集 ticking 实体子集（避免 inactive 实体浪费距离计算）
        // 修复：使用缓存的缓冲区，避免每次重算都创建新数组
        final int entityCount = this.regionizedWorldData.getEntityCount();
        ensureBufferCapacity(entityCount);
        final Entity[] allTicking = this.tickingBuffer;
        this.collectCount = 0;
        this.regionizedWorldData.forEachTickingEntity(this.collectTicking);
        final int n = this.collectCount;

        final List<ServerPlayer> players = this.regionizedWorldData.getLocalPlayers();

        // 记录玩家位置（用于下次重算判断，per-player）；
        // 已有玩家的 double[3] 原地更新复用，只为新玩家分配，
        // 离场玩家随后清退（id 缓冲复用，玩家数通常个位数，
        // 线性比对足够，不为此分配 Set/装箱）。
        if (this.playerIdsBuffer.length < players.size()) {
            this.playerIdsBuffer = new int[Math.max(players.size(),
                    this.playerIdsBuffer.length * 3 / 2)];
        }
        int playerIdCount = 0;
        for (final ServerPlayer p : players) {
            this.playerIdsBuffer[playerIdCount++] = p.getId();
            double[] pos = this.lastRecalcPlayerPos.get(p.getId());
            if (pos == null) {
                pos = new double[3];
                this.lastRecalcPlayerPos.put(p.getId(), pos);
            }
            pos[0] = p.getX();
            pos[1] = p.getY();
            pos[2] = p.getZ();
        }
        if (this.lastRecalcPlayerPos.size() > playerIdCount) {
            final java.util.Iterator<Integer> it =
                    this.lastRecalcPlayerPos.keySet().iterator();
            while (it.hasNext()) {
                final int id = it.next();
                boolean present = false;
                for (int i = 0; i < playerIdCount; i++) {
                    if (this.playerIdsBuffer[i] == id) {
                        present = true;
                        break;
                    }
                }
                if (!present) {
                    it.remove();
                }
            }
        }

        // 增量追加的已知集随重算重建（含超远 skip 的实体）
        this.knownEntities.clear();
        for (int i = 0; i < n; i++) {
            this.knownEntities.add(allTicking[i]);
        }
        this.lastSeenEntityCount = entityCount;

        if (n == 0) {
            // Drop stale references from the previous recompute: the
            // buffer is retained at peak capacity, so without clearing
            // it would keep removed entities (and their chunk/world
            // graphs) alive indefinitely.
            java.util.Arrays.fill(allTicking, null);
            this.sortedBuckets = new int[0];
            this.sortedTicking = EMPTY_ENTITY_ARRAY;
            this.skippedCount = 0;
            return;
        }

        // 计算每个 entity 到最近玩家的距离平方
        final int[] bucketsIdx = this.bucketsIdxBuffer;
        if (players.isEmpty()) {
            // 无玩家：所有实体都视为"超远"（直接 skip）—— 安全策略
            for (int i = 0; i < n; i++) {
                bucketsIdx[i] = this.buckets;
            }
        } else {
            final double maxDistSq = (double) this.maxDistanceChunks * 16.0 * (double) this.maxDistanceChunks * 16.0;
            // perf round5: player grid with cell = max distance, so the
            // 3x3 neighbouring cells contain every player that could be
            // within range; anyone further out is > maxDist on x or z.
            // Replaces the O(entities x players) scan.
            final double cell = Math.max(16.0, this.maxDistanceChunks * 16.0);
            // 复用网格 map 与 cell 列表（分配复用低风险项）：
            // 清空各列表保留容量，key 集只增不减、由玩家活动
            // 范围决定规模，与 classify 缓冲同一口径。
            final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<java.util.List<ServerPlayer>>
                    grid = this.playerGrid;
            for (final java.util.List<ServerPlayer> cellPlayers : grid.values()) {
                cellPlayers.clear();
            }
            for (final ServerPlayer p : players) {
                final long key = ((long) (int) Math.floor(p.getX() / cell) << 32)
                        | ((int) Math.floor(p.getZ() / cell) & 0xffffffffL);
                java.util.List<ServerPlayer> cellPlayers = grid.get(key);
                if (cellPlayers == null) {
                    cellPlayers = new java.util.ArrayList<>();
                    grid.put(key, cellPlayers);
                }
                cellPlayers.add(p);
            }
            for (int i = 0; i < n; i++) {
                final Entity e = allTicking[i];
                double min = Double.MAX_VALUE;
                final int ecx = (int) Math.floor(e.getX() / cell);
                final int ecz = (int) Math.floor(e.getZ() / cell);
                for (int gx = ecx - 1; gx <= ecx + 1 && min >= maxDistSq / this.buckets; gx++) {
                    for (int gz = ecz - 1; gz <= ecz + 1; gz++) {
                        final java.util.List<ServerPlayer> cellPlayers =
                                grid.get(((long) gx << 32) | (gz & 0xffffffffL));
                        if (cellPlayers == null) continue;
                        for (final ServerPlayer p : cellPlayers) {
                            final double d = e.distanceToSqr(p);
                            if (d < min) min = d;
                        }
                    }
                }
                if (min >= maxDistSq) {
                    bucketsIdx[i] = this.buckets; // 超远 —— 本 tick skip
                } else {
                    // 距离平方 → 桶索引（线性分桶到 [0, buckets-1]）
                    final double ratio = min / maxDistSq; // [0, 1)
                    bucketsIdx[i] = Math.min(this.buckets - 1, (int) (ratio * this.buckets));
                }
            }
        }

        // 按桶索引 stable sort（保持 entityTickList 原顺序）
        // 修复：使用缓存的 perm 缓冲区
        // Mili fix: 只排 [0, n) —— n 是本轮 forEachTickingEntity 实际收集的
        // ticking 实体数，而 permBuffer 是按历史峰值扩容的缓存（容量可 > n）。
        // 此前排整个 buffer，尾部残留的旧索引（或初始 0）会混入排序结果，
        // 造成实体重复 tick / 漏 tick，残留索引还可能越过本轮 bucketsIdx
        // 有效范围。排完把尾部填 -1 哨兵，避免残留值被误读。
        final int[] perm = this.permBuffer;
        for (int i = 0; i < n; i++) perm[i] = i;
        IntArrays.stableSort(perm, 0, n, this.bucketOrder);
        java.util.Arrays.fill(perm, n, perm.length, -1);

        // 按排序后顺序构建 sortedTicking
        int keepCount = 0;
        for (int i = 0; i < n; i++) {
            if (bucketsIdx[perm[i]] >= this.buckets) {
                break; // 桶索引 == buckets 表示 skip
            }
            keepCount++;
        }
        final Entity[] sorted = new Entity[keepCount];
        final int[] sortedBucketValues = new int[keepCount];
        for (int i = 0; i < keepCount; i++) {
            sorted[i] = allTicking[perm[i]];
            sortedBucketValues[i] = bucketsIdx[perm[i]];
        }
        // COW 发布（同增量追加）：新数组整体替换，不改旧数组
        this.sortedBuckets = sortedBucketValues;
        this.sortedTicking = sorted;
        this.skippedCount = n - keepCount;
        // Clear the buffer tail beyond this round's n (see n==0 case):
        // sorted holds its own references, the buffer must not retain
        // entities that left the ticking set.
        java.util.Arrays.fill(allTicking, n, allTicking.length, null);
    }

    private static final Entity[] EMPTY_ENTITY_ARRAY = new Entity[0];

    /** 用于 {@link EntityTickDispatcher} 在 region 销毁时清理缓存 */
    public void clear() {
        java.util.Arrays.fill(this.tickingBuffer, null);
        java.util.Arrays.fill(this.freshBuffer, null);
        this.sortedBuckets = new int[0];
        this.sortedTicking = EMPTY_ENTITY_ARRAY;
        this.skippedCount = 0;
        this.lastRecalcTickCounter = -1L;
        this.hasLastRecalcPlayerPos = false;
        this.lastRecalcPlayerPos.clear();
        this.knownEntities.clear();
        this.pendingNew.clear();
        this.lastSeenEntityCount = -1;
        for (final java.util.List<ServerPlayer> cellPlayers : this.playerGrid.values()) {
            cellPlayers.clear();
        }
    }

    public long getRegionId() {
        return this.regionId;
    }

    /**
     * 强制下次 {@link #getSortedTicking} 调用重算（跳过 interval 检查）——
     * 用于新加载实体预热后让新实体立即进入排序。
     */
    public void invalidateRecalc() {
        this.lastRecalcTickCounter = -1L;
    }
}