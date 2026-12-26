import java.io.*;
import java.net.*;
import java.lang.reflect.*;
import java.lang.instrument.Instrumentation;
import java.text.Normalizer;
import java.util.*;
import java.awt.Component;
import java.awt.Container;
import java.awt.Graphics2D;
import java.awt.Window;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class GameBridgeAgent implements Runnable, ThreadFactory {
    private static Instrumentation instrumentation;
    private static int serverPort = Integer.getInteger("nro.bridge.port", 28888).intValue();
    private static volatile boolean running = true;
    private static volatile Thread serverThread = null;
    private static volatile Thread watchdogThread = null;
    private static volatile Thread inputReaperThread = null;
    private static volatile ServerSocket activeServerSocket = null;
    private static volatile ExecutorService httpExecutor = null;
    private static final AtomicInteger workerCounter = new AtomicInteger(0);
    private static final AtomicBoolean shutdownHookRegistered = new AtomicBoolean(false);
    private static final Object farmLock = new Object();
    private static final Object loginLock = new Object();
    private static final Object screenshotLock = new Object();
    private static final Object inputStateLock = new Object();
    private static final ConcurrentHashMap<Integer, Long> heldKeys = new ConcurrentHashMap<Integer, Long>();
    private static volatile boolean pointerHeld = false;
    private static volatile int lastPointerX = 120;
    private static volatile int lastPointerY = 180;
    private static volatile long lastPointerTouchMs = 0L;
    private static final long INPUT_HOLD_TIMEOUT_MS = 3500L;
    private static volatile Thread directLoginThread = null;
    private static final int MAX_HTTP_BODY_BYTES = 65536;
    private static final int MAX_HTTP_HEADER_LINES = 64;
    private static final int MAX_HTTP_LINE_BYTES = 8192;

    private static final int TASK_HTTP_SERVER = 1;
    private static final int TASK_HANDLE_CLIENT = 2;
    private static final int TASK_WATCHDOG = 3;
    private static final int TASK_DIRECT_LOGIN = 4;
    private static final int TASK_AUTO_FARM = 5;
    private static final int TASK_SHUTDOWN = 6;
    private static final int TASK_JVM_RESTART = 7;
    private static final int TASK_INPUT_REAPER = 8;

    private final int taskType;
    private final Socket clientSocket;
    private final String loginUser;
    private final String loginPass;
    private final int loginServer;
    private final boolean farmNeedTravel;
    private final Integer farmInitialMap;
    private final int farmTargetMap;
    private final String farmMode;

    public GameBridgeAgent() {
        this(0, null, null, null, 0, false, null, -1, null);
    }

    private GameBridgeAgent(int taskType, Socket clientSocket, String loginUser, String loginPass, int loginServer,
                            boolean farmNeedTravel, Integer farmInitialMap, int farmTargetMap, String farmMode) {
        this.taskType = taskType;
        this.clientSocket = clientSocket;
        this.loginUser = loginUser;
        this.loginPass = loginPass;
        this.loginServer = loginServer;
        this.farmNeedTravel = farmNeedTravel;
        this.farmInitialMap = farmInitialMap;
        this.farmTargetMap = farmTargetMap;
        this.farmMode = farmMode;
    }

    public Thread newThread(Runnable r) {
        Thread t = new Thread(r, "NRO-Bridge-Worker-" + workerCounter.incrementAndGet());
        t.setDaemon(true);
        return t;
    }

    private static synchronized ExecutorService getHttpExecutor() {
        if (httpExecutor == null || httpExecutor.isShutdown()) {
            ThreadPoolExecutor exec = new ThreadPoolExecutor(
                4,
                16,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(64),
                new GameBridgeAgent()
            );
            exec.allowCoreThreadTimeOut(true);
            httpExecutor = exec;
        }
        return httpExecutor;
    }

    private static void registerShutdownHook() {
        if (shutdownHookRegistered.compareAndSet(false, true)) {
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(
                    new GameBridgeAgent(TASK_SHUTDOWN, null, null, null, 0, false, null, -1, null),
                    "NRO-Bridge-Shutdown"
                ));
            } catch (Throwable ignored) {}
        }
    }

    private static void shutdownBridge() {
        running = false;
        releaseAllInputs();
        synchronized (inputStateLock) {
            inputStateLock.notifyAll();
        }
        ServerSocket ss = activeServerSocket;
        if (ss != null && !ss.isClosed()) {
            try { ss.close(); } catch (Throwable ignored) {}
        }
        ExecutorService exec = httpExecutor;
        if (exec != null) {
            try { exec.shutdownNow(); } catch (Throwable ignored) {}
        }
    }

    public void run() {
        if (taskType == TASK_HTTP_SERVER) {
            runHttpServerLoop();
        } else if (taskType == TASK_HANDLE_CLIENT) {
            handleClient(clientSocket);
        } else if (taskType == TASK_WATCHDOG) {
            runWatchdogLoop();
        } else if (taskType == TASK_DIRECT_LOGIN) {
            runDirectLoginWorker(loginUser, loginPass, loginServer);
        } else if (taskType == TASK_AUTO_FARM) {
            runAutoFarmWorker(farmNeedTravel, farmInitialMap, farmTargetMap, farmMode);
        } else if (taskType == TASK_SHUTDOWN) {
            shutdownBridge();
        } else if (taskType == TASK_JVM_RESTART) {
            runCleanJvmRestart();
        } else if (taskType == TASK_INPUT_REAPER) {
            runInputReaperLoop();
        }
    }

    // Keep track of background farm task & persistent 24/7 state
    private static volatile Thread farmThread = null;
    private static volatile boolean autoFarmActive = false;
    // True once a farm target or an explicit stop is known (state file or user action); env vars must not override it
    private static volatile boolean farmChoiceSaved = false;
    private static volatile int autoFarmMap = -1;
    private static volatile int autoFarmZone = -1;
    private static volatile String autoFarmMode = "all";
    private static volatile long lastWatchdogTravelMs = 0L;
    private static volatile int xmapStallMap = -1;
    private static volatile long xmapStallSinceMs = 0L;
    private static volatile long buyingTdltSinceMs = 0L;
    private static volatile boolean buyingTdlt = false;
    private static volatile long lastTdltBuyAttemptMs = 0L;
    private static volatile long lastTdltBuyFailMs = 0L;
    private static volatile long lastTdltLogMs = 0L;
    private static volatile Boolean autoBuyTdltPref = null; // null=auto (ON in tdlt, OFF in all/ts), TRUE=force ON, FALSE=force OFF
    private static volatile int tdltBuyQty = 1;
    private static volatile String lastTdltStatus = "";
    private static volatile Thread buyTdltThread = null;
    private static volatile boolean autoClaimFreeCharm = true;
    private static volatile String freeCharmKeywords = "";
    private static volatile String freeCharmDone = ""; // "yyyy-MM-dd,<character key>,..." for the current day only
    private static volatile boolean claimingFreeCharm = false;
    private static volatile long claimingFreeCharmSinceMs = 0L;
    private static volatile long lastFreeCharmFailMs = 0L;
    private static volatile long firstInGameForCharmMs = 0L;
    private static volatile boolean freeCharmPendingAfterReconnect = false;
    private static volatile String lastFreeCharmStatus = "";
    private static volatile Thread claimFreeCharmThread = null;
    private static volatile boolean autoCleanBag = true;
    private static volatile boolean cleaningBag = false;
    private static volatile long cleaningBagSinceMs = 0L;
    private static volatile long lastCleanAttemptMs = 0L;
    private static volatile long lastPeriodicCleanMs = 0L;
    private static final long AUTO_CLEAN_INTERVAL_MS = 30L * 60L * 1000L; // 30 minutes
    private static volatile long lastDropFailMs = 0L;
    private static volatile long lastSellFailMs = 0L;
    private static volatile int bagCleanedCount = 0;
    private static volatile String lastCleanStatus = "";
    private static volatile String lastTrashError = "";
    private static volatile String lastBoxTransferError = "";
    private static volatile boolean farmFallbackActive = false;
    private static volatile long lastPeaUseMs = 0L;
    private static volatile long autoPickStuckSinceMs = 0L;
    private static volatile long lcduiStuckSinceMs = 0L;
    private static volatile long lastDownloadClickMs = 0L;
    private static volatile long lastUpdateDismissMs = 0L;
    private static volatile Thread cleanBagThread = null;
    private static volatile String lastXmapError = "";
    private static volatile String lastLoginError = "";
    private static volatile String lastLoginUser = ""; // in-memory only; never persisted or logged
    private static volatile String lastLoginPass = ""; // in-memory only; never persisted or logged
    private static String lastWatchdogErrorMsg = ""; // watchdog thread only
    private static long lastWatchdogErrorMs = 0L;
    private static volatile int lastLoginServer = 0;
    private static volatile long disconnectedSinceMs = 0L;
    private static volatile long lastReconnectAttemptMs = 0L;
    private static volatile long lastReconnectFailMs = 0L;
    private static volatile int reconnectAttempts = 0;
    private static volatile boolean everInGame = false;
    private static volatile boolean manualAccountSwitch = false;

    private static class TrashEntry {
        final int id;
        final String name;
        final String action; // "sell" or "drop"
        TrashEntry(int id, String name, String action) {
            this.id = id;
            this.name = (name != null && !name.trim().isEmpty()) ? name.trim() : ("Item #" + id);
            this.action = "drop".equalsIgnoreCase(action) ? "drop" : "sell";
        }
    }
    private static final Map<Integer, TrashEntry> trashList = new LinkedHashMap<Integer, TrashEntry>();
    private static volatile boolean trashListLoaded = false;

    private static File getTrashListFile() {
        File dataDir = new File("/data");
        if (dataDir.exists() && dataDir.isDirectory() && dataDir.canWrite()) {
            return new File(dataDir, "trash_items.json");
        }
        String home = System.getProperty("user.home", ".");
        return new File(home, "trash_items.json");
    }

    public static synchronized void saveTrashList() {
        FileOutputStream fos = null;
        File tmp = null;
        try {
            File f = getTrashListFile();
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (TrashEntry e : trashList.values()) {
                if (!first) sb.append(",");
                first = false;
                sb.append("{\"id\":").append(e.id)
                  .append(",\"name\":\"").append(escapeJson(e.name)).append("\"")
                  .append(",\"action\":\"").append(escapeJson(e.action)).append("\"}");
            }
            sb.append("]");
            byte[] payload = sb.toString().getBytes("UTF-8");
            tmp = new File(f.getAbsolutePath() + ".tmp");
            fos = new FileOutputStream(tmp);
            fos.write(payload);
            fos.getFD().sync();
            fos.close();
            fos = null;
            if (!tmp.renameTo(f)) {
                fos = new FileOutputStream(f);
                fos.write(payload);
                fos.close();
                fos = null;
                tmp.delete();
            }
            tmp = null;
        } catch (Throwable t) {
            System.out.println("[BRIDGE] saveTrashList error: " + t);
        } finally {
            if (fos != null) try { fos.close(); } catch (Throwable ignored) {}
            if (tmp != null && tmp.exists()) try { tmp.delete(); } catch (Throwable ignored) {}
        }
    }

    public static synchronized void loadTrashList() {
        if (trashListLoaded) return;
        trashListLoaded = true;
        BufferedReader br = null;
        try {
            File f = getTrashListFile();
            if (f.exists()) {
                br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                String s = sb.toString();
                trashList.clear();
                int pos = 0;
                while (pos < s.length()) {
                    int objStart = s.indexOf('{', pos);
                    if (objStart < 0) break;
                    int objEnd = s.indexOf('}', objStart);
                    if (objEnd < 0) break;
                    String obj = s.substring(objStart, objEnd + 1);
                    int id = extractIntJson(obj, "id", -1);
                    String name = extractStrJson(obj, "name", "");
                    String action = extractStrJson(obj, "action", "drop");
                    if (id >= 0) {
                        trashList.put(Integer.valueOf(id), new TrashEntry(id, name, action));
                    }
                    pos = objEnd + 1;
                }
            }
            // Seed optional env-var drop rules (e.g. NRO_TRASH_DROP=225,20) so they survive ephemeral container redeploys
            // without overwriting explicit user rules loaded from trash_items.json.
            String envDrop = System.getenv("NRO_TRASH_DROP");
            if (envDrop != null && !envDrop.trim().isEmpty()) {
                String[] parts = envDrop.split(",");
                for (int i = 0; i < parts.length; i++) {
                    String p = parts[i].trim();
                    if (p.isEmpty()) continue;
                    try {
                        int tid = Integer.parseInt(p);
                        if (tid >= 0 && !trashList.containsKey(Integer.valueOf(tid))) {
                            trashList.put(Integer.valueOf(tid), new TrashEntry(tid, "Item #" + tid, "drop"));
                        }
                    } catch (Throwable ignored) {}
                }
            }
            System.out.println("[BRIDGE] Loaded " + trashList.size() + " trash item rule(s).");
        } catch (Throwable t) {
            System.out.println("[BRIDGE] loadTrashList error: " + t);
        } finally {
            if (br != null) try { br.close(); } catch (Throwable ignored) {}
        }
    }

    private static synchronized List<Map<String, Object>> getTrashListAsList() {
        loadTrashList();
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(trashList.size());
        for (TrashEntry e : trashList.values()) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", e.id);
            m.put("name", e.name);
            m.put("action", e.action);
            out.add(m);
        }
        return out;
    }

    private static synchronized String getTrashActionById(int templateId) {
        loadTrashList();
        TrashEntry e = trashList.get(Integer.valueOf(templateId));
        return (e != null) ? e.action : null;
    }

    private static Object findItemByTemplateIdInBagOrBox(int templateId) {
        try {
            Object myChar = getMyChar();
            if (myChar == null) return null;
            String[] fields = new String[]{"b", "c"};
            for (int f = 0; f < fields.length; f++) {
                Field fArr = getTypedFieldByTypeName(myChar.getClass(), fields[f], "nro.cD[]");
                Object raw = (fArr != null) ? fArr.get(myChar) : null;
                if (!(raw instanceof Object[])) continue;
                Object[] arr = (Object[]) raw;
                for (int i = 0; i < arr.length; i++) {
                    Object it = arr[i];
                    if (it == null) continue;
                    Field fTpl = getTypedFieldByTypeName(it.getClass(), "a", "nro.cH");
                    Object tpl = (fTpl != null) ? fTpl.get(it) : null;
                    if (tpl == null) continue;
                    Field fId = getTypedField(tpl.getClass(), "N", short.class);
                    if (fId != null && (fId.getShort(tpl) & 0xFFFF) == templateId) {
                        return it;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static synchronized boolean setTrashItem(int templateId, String name, String action) {
        loadTrashList();
        lastTrashError = "";
        if (templateId < 0) {
            lastTrashError = "ID vật phẩm không hợp lệ.";
            return false;
        }
        String normAction = "drop".equalsIgnoreCase(action) ? "drop" : "sell";
        String lowerName = (name != null) ? name.toLowerCase(Locale.ROOT) : "";
        if (lowerName.contains("set kích hoạt") || lowerName.contains("[skh]")) {
            lastTrashError = "Không được phép thêm đồ Set Kích Hoạt (SKH) vào danh sách rác.";
            return false;
        }
        // Check actual live item in bag/box if present: hard-block SKH and SPL items
        Object liveItem = findItemByTemplateIdInBagOrBox(templateId);
        if (liveItem != null) {
            if (isSkhItem(liveItem)) {
                lastTrashError = "Vật phẩm này là đồ Set Kích Hoạt (SKH), không được phép bán hoặc vứt.";
                return false;
            }
            if (hasStarOption(liveItem)) {
                lastTrashError = "Vật phẩm này có Sao Pha Lê (SPL), không được phép đưa vào danh sách rác.";
                return false;
            }
            try {
                Field fTpl = getTypedFieldByTypeName(liveItem.getClass(), "a", "nro.cH");
                Object tpl = (fTpl != null) ? fTpl.get(liveItem) : null;
                Field fN = (tpl != null) ? getTypedField(tpl.getClass(), "b", String.class) : null;
                if (fN != null && fN.get(tpl) != null) {
                    name = String.valueOf(fN.get(tpl));
                }
            } catch (Throwable ignored) {}
        }
        trashList.put(Integer.valueOf(templateId), new TrashEntry(templateId, name, normAction));
        saveTrashList();
        if ("drop".equals(normAction)) {
            lastDropFailMs = 0L;
        } else {
            lastSellFailMs = 0L;
        }
        System.out.println("[BRIDGE] Trash rule set: id=" + templateId + " name=" + name + " action=" + normAction);
        return true;
    }

    public static synchronized boolean removeTrashItem(int templateId) {
        loadTrashList();
        TrashEntry removed = trashList.remove(Integer.valueOf(templateId));
        if (removed != null) {
            saveTrashList();
            System.out.println("[BRIDGE] Trash rule removed: id=" + templateId + " (" + removed.name + ")");
            return true;
        }
        return false;
    }

    private static File getStateFile() {
        File dataDir = new File("/data");
        if (dataDir.exists() && dataDir.isDirectory() && dataDir.canWrite()) {
            return new File(dataDir, "autofarm_state.json");
        }
        String home = System.getProperty("user.home", ".");
        return new File(home, "autofarm_state.json");
    }

    public static synchronized void saveAutoFarmState() {
        FileOutputStream fos = null;
        File tmp = null;
        try {
            File f = getStateFile();
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            String modeVal = (autoFarmMode != null && !autoFarmMode.isEmpty()) ? autoFarmMode : "all";
            String json = "{\"active\":" + autoFarmActive +
                          ",\"map\":" + autoFarmMap +
                          ",\"zone\":" + autoFarmZone +
                          ",\"mode\":\"" + escapeJson(modeVal) + "\"" +
                          ",\"auto_clean\":" + autoCleanBag +
                          ",\"auto_buy_tdlt_pref\":\"" + escapeJson(getAutoBuyTdltPrefString()) + "\"" +
                          ",\"tdlt_buy_qty\":" + tdltBuyQty +
                          ",\"auto_claim_free_charm\":" + autoClaimFreeCharm +
                          ",\"free_charm_keywords\":\"" + escapeJson(freeCharmKeywords != null ? freeCharmKeywords : "") + "\"" +
                          ",\"free_charm_done\":\"" + escapeJson(freeCharmDone) + "\"" +
                          ",\"server\":" + lastLoginServer +
                          ",\"updated_at\":" + System.currentTimeMillis() + "}";
            byte[] payload = json.getBytes("UTF-8");
            tmp = new File(f.getAbsolutePath() + ".tmp");
            fos = new FileOutputStream(tmp);
            fos.write(payload);
            fos.getFD().sync();
            fos.close();
            fos = null;
            if (!tmp.renameTo(f)) {
                fos = new FileOutputStream(f);
                fos.write(payload);
                fos.close();
                fos = null;
                tmp.delete();
            }
            tmp = null;
        } catch (Throwable t) {
            System.out.println("[BRIDGE] saveAutoFarmState error: " + t);
        } finally {
            if (fos != null) {
                try { fos.close(); } catch (Throwable ignored) {}
            }
            if (tmp != null && tmp.exists()) {
                try { tmp.delete(); } catch (Throwable ignored) {}
            }
        }
    }

    public static synchronized void loadAutoFarmState() {
        BufferedReader br = null;
        boolean stateFileExisted = false;
        try {
            File f = getStateFile();
            if (f.exists()) {
                stateFileExisted = true;
                br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                String s = sb.toString();
                autoFarmActive = s.contains("\"active\":true") || s.contains("\"active\": true");
                autoFarmMap = extractIntJson(s, "map", -1);
                autoFarmZone = extractIntJson(s, "zone", -1);
                String m = extractStrJson(s, "mode", "all");
                autoFarmMode = (m != null && !m.isEmpty()) ? m : "all";
                if (s.contains("\"auto_clean\":false") || s.contains("\"auto_clean\": false")) {
                    autoCleanBag = false;
                } else if (s.contains("\"auto_clean\":true") || s.contains("\"auto_clean\": true")) {
                    autoCleanBag = true;
                }
                farmChoiceSaved = autoFarmActive || autoFarmMap >= 0;
                int savedSv = extractIntJson(s, "server", 0);
                if (savedSv > 0) {
                    lastLoginServer = savedSv;
                }
                if (s.contains("\"auto_buy_tdlt_pref\"")) {
                    String prefStr = extractStrJson(s, "auto_buy_tdlt_pref", "auto");
                    if ("on".equalsIgnoreCase(prefStr) || "true".equalsIgnoreCase(prefStr) || "1".equals(prefStr)) {
                        autoBuyTdltPref = Boolean.TRUE;
                    } else if ("off".equalsIgnoreCase(prefStr) || "false".equalsIgnoreCase(prefStr) || "0".equals(prefStr)) {
                        autoBuyTdltPref = Boolean.FALSE;
                    } else {
                        autoBuyTdltPref = null;
                    }
                }
                int savedQty = extractIntJson(s, "tdlt_buy_qty", -1);
                if (savedQty >= 1) {
                    tdltBuyQty = Math.max(1, Math.min(20, savedQty));
                }
                if (s.contains("\"auto_claim_free_charm\":false") || s.contains("\"auto_claim_free_charm\": false")) {
                    autoClaimFreeCharm = false;
                } else if (s.contains("\"auto_claim_free_charm\":true") || s.contains("\"auto_claim_free_charm\": true")) {
                    autoClaimFreeCharm = true;
                }
                if (s.contains("\"free_charm_keywords\"")) {
                    freeCharmKeywords = sanitizeFreeCharmKeywords(extractStrJson(s, "free_charm_keywords", ""));
                }
                freeCharmDone = extractStrJson(s, "free_charm_done", "");
            }

            // Seed optional daily free charm env vars when missing from state file
            String envFreeCharm = System.getenv("NRO_AUTO_CLAIM_FREE_CHARM");
            if (!stateFileExisted && envFreeCharm != null && !envFreeCharm.trim().isEmpty()) {
                String fc = envFreeCharm.trim().toLowerCase(Locale.ROOT);
                if ("0".equals(fc) || "false".equals(fc) || "off".equals(fc)) {
                    autoClaimFreeCharm = false;
                } else if ("1".equals(fc) || "true".equals(fc) || "on".equals(fc)) {
                    autoClaimFreeCharm = true;
                }
            }
            String envFreeCharmKw = System.getenv("NRO_FREE_CHARM_KEYWORDS");
            if ((!stateFileExisted || freeCharmKeywords == null || freeCharmKeywords.isEmpty()) &&
                envFreeCharmKw != null && !envFreeCharmKw.trim().isEmpty()) {
                freeCharmKeywords = sanitizeFreeCharmKeywords(envFreeCharmKw);
            }

            // Seed optional TDLT auto-buy env vars when missing from state file
            String envAutoBuy = System.getenv("NRO_AUTO_BUY_TDLT");
            if (!stateFileExisted || (envAutoBuy != null && !envAutoBuy.trim().isEmpty() && autoBuyTdltPref == null)) {
                if (envAutoBuy != null && !envAutoBuy.trim().isEmpty()) {
                    String ab = envAutoBuy.trim().toLowerCase(Locale.ROOT);
                    if ("1".equals(ab) || "true".equals(ab) || "on".equals(ab)) {
                        autoBuyTdltPref = Boolean.TRUE;
                    } else if ("0".equals(ab) || "false".equals(ab) || "off".equals(ab)) {
                        autoBuyTdltPref = Boolean.FALSE;
                    }
                }
            }
            String envBuyQty = System.getenv("NRO_TDLT_BUY_QTY");
            if (!stateFileExisted && envBuyQty != null && !envBuyQty.trim().isEmpty()) {
                try {
                    int eq = Integer.parseInt(envBuyQty.trim());
                    if (eq >= 1) tdltBuyQty = Math.max(1, Math.min(20, eq));
                } catch (Throwable ignored) {}
            }

            // Seed missing AutoFarm target from env vars (e.g. ephemeral container redeploy where /data is wiped)
            // without overriding an explicit "active:false" stop saved in autofarm_state.json.
            int envMap = -1;
            String rawEnvMap = System.getenv("NRO_FARM_MAP");
            if (rawEnvMap != null && !rawEnvMap.trim().isEmpty()) {
                try { envMap = Integer.parseInt(rawEnvMap.trim()); } catch (Throwable ignored) {}
            }
            int envZone = -1;
            String rawEnvZone = System.getenv("NRO_FARM_ZONE");
            if (rawEnvZone != null && !rawEnvZone.trim().isEmpty()) {
                try { envZone = Integer.parseInt(rawEnvZone.trim()); } catch (Throwable ignored) {}
            }
            String rawEnvMode = System.getenv("NRO_FARM_MODE");
            String envMode = (rawEnvMode != null) ? rawEnvMode.trim().toLowerCase(Locale.ROOT) : "";
            if (!"all".equals(envMode) && !"ts".equals(envMode) && !"tdlt".equals(envMode)) {
                envMode = "";
            }
            String rawEnvAuto = System.getenv("NRO_AUTO_FARM");
            String envAuto = (rawEnvAuto != null) ? rawEnvAuto.trim() : "";
            boolean envWantFarm = "1".equals(envAuto) || (envMap >= 0 && !"0".equals(envAuto));

            if (!stateFileExisted) {
                if (envWantFarm) autoFarmActive = true;
                if (envMap >= 0) autoFarmMap = envMap;
                if (envZone >= 0) autoFarmZone = envZone;
                if (!envMode.isEmpty()) autoFarmMode = envMode;
                String rawEnvSv = System.getenv("NRO_SERVER");
                if (rawEnvSv != null && !rawEnvSv.trim().isEmpty()) {
                    try {
                        int envSv = Integer.parseInt(rawEnvSv.trim());
                        if (envSv > 0) lastLoginServer = envSv;
                    } catch (Throwable ignored) {}
                }
            } else if (autoFarmActive) {
                if (autoFarmMap < 0 && envMap >= 0) autoFarmMap = envMap;
                if (autoFarmZone < 0 && envZone >= 0) autoFarmZone = envZone;
            }

            System.out.println("[BRIDGE] Loaded persisted AutoFarm state (file=" + stateFileExisted + "): active=" + autoFarmActive +
                               ", map=" + autoFarmMap + ", zone=" + autoFarmZone + ", mode=" + autoFarmMode +
                               ", auto_clean=" + autoCleanBag + ", server=" + lastLoginServer);
            loadTrashList();
        } catch (Throwable t) {
            System.out.println("[BRIDGE] loadAutoFarmState error: " + t);
        } finally {
            if (br != null) {
                try { br.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static int extractIntJson(String json, String key, int defVal) {
        try {
            String pat = "\"" + key + "\":";
            int idx = json.indexOf(pat);
            if (idx < 0) return defVal;
            int start = idx + pat.length();
            while (start < json.length() && Character.isWhitespace(json.charAt(start))) start++;
            int end = start;
            if (end < json.length() && (json.charAt(end) == '-' || Character.isDigit(json.charAt(end)))) {
                end++;
                while (end < json.length() && Character.isDigit(json.charAt(end))) end++;
                return Integer.parseInt(json.substring(start, end));
            }
        } catch (Throwable ignored) {}
        return defVal;
    }

    private static String extractStrJson(String json, String key, String defVal) {
        try {
            String pat = "\"" + key + "\":";
            int idx = json.indexOf(pat);
            if (idx < 0) return defVal;
            int start = idx + pat.length();
            while (start < json.length() && Character.isWhitespace(json.charAt(start))) start++;
            if (start >= json.length() || json.charAt(start) != '"') return defVal;
            start++;
            StringBuilder out = new StringBuilder();
            for (int i = start; i < json.length(); i++) {
                char c = json.charAt(i);
                if (c == '\\' && i + 1 < json.length()) {
                    char next = json.charAt(++i);
                    if (next == 'n') out.append('\n');
                    else if (next == 'r') out.append('\r');
                    else if (next == 't') out.append('\t');
                    else out.append(next);
                } else if (c == '"') {
                    return out.toString();
                } else {
                    out.append(c);
                }
            }
        } catch (Throwable ignored) {}
        return defVal;
    }

    // Return {display, curDisplayable, gameCanvas} when an LCDUI screen (TextBox, Form, List, Alert)
    // has replaced the DragonBoy Canvas on Display; otherwise return null.
    private static Object[] getNonCanvasLcduiContext() {
        try {
            Class<?> clsCr = getGameClass("nro.cr");
            if (clsCr == null) return null;
            Field fCanvas = getTypedFieldByTypeName(clsCr, "a", "nro.cr");
            Object canvas = (fCanvas != null) ? fCanvas.get(null) : null;
            if (canvas == null) return null;
            Class<?> mbCls = Class.forName("org.microemu.MIDletBridge", false, ClassLoader.getSystemClassLoader());
            Object curMidlet = mbCls.getMethod("getCurrentMIDlet").invoke(null);
            if (curMidlet == null || curMidlet.getClass().getName().endsWith("Launcher")) return null;
            ClassLoader midCl = canvas.getClass().getClassLoader();
            if (midCl == null) midCl = ClassLoader.getSystemClassLoader();
            Class<?> dispCls = Class.forName("javax.microedition.lcdui.Display", false, midCl);
            Class<?> midletCls = Class.forName("javax.microedition.lcdui.MIDlet", false, midCl);
            Object display = dispCls.getMethod("getDisplay", midletCls).invoke(null, curMidlet);
            if (display == null) return null;
            Object curDisp = dispCls.getMethod("getCurrent").invoke(display);
            if (curDisp != null && curDisp != canvas) {
                return new Object[]{ display, curDisp, canvas };
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // Trigger Cancel ("Hủy") or OK ("OK") command on an active LCDUI screen (TextBox/Form/List/Alert)
    // and ensure Display returns to the DragonBoy Canvas so the user can never get stuck.
    public static boolean handleLcduiScreenAction(boolean accept) {
        try {
            Object[] ctx = getNonCanvasLcduiContext();
            if (ctx == null) return false;
            Object display = ctx[0];
            Object curDisp = ctx[1];
            Object canvas = ctx[2];
            ClassLoader midCl = canvas.getClass().getClassLoader();
            if (midCl == null) midCl = ClassLoader.getSystemClassLoader();
            Class<?> displayableCls = Class.forName("javax.microedition.lcdui.Displayable", false, midCl);

            boolean invokedCmd = false;
            try {
                // MicroEmulator Displayable stores commands in Vector/List field and listener in cmdListener
                Object listener = null;
                Vector cmdsVec = null;
                for (Class<?> c = curDisp.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                    Field[] fs = c.getDeclaredFields();
                    for (int i = 0; i < fs.length; i++) {
                        Field f = fs[i];
                        f.setAccessible(true);
                        String tn = f.getType().getName();
                        if (listener == null && tn.endsWith("CommandListener")) {
                            Object val = f.get(curDisp);
                            if (val != null) listener = val;
                        } else if (cmdsVec == null && (tn.equals("java.util.Vector") || f.getName().toLowerCase(Locale.ROOT).contains("command"))) {
                            Object val = f.get(curDisp);
                            if (val instanceof Vector) {
                                Vector v = (Vector) val;
                                if (!v.isEmpty() && v.elementAt(0) != null && v.elementAt(0).getClass().getName().endsWith("Command")) {
                                    cmdsVec = v;
                                }
                            }
                        }
                    }
                }
                if (listener != null && cmdsVec != null && !cmdsVec.isEmpty()) {
                    Object chosen = null;
                    int bestScore = -1;
                    for (int i = 0; i < cmdsVec.size(); i++) {
                        Object cmd = cmdsVec.elementAt(i);
                        if (cmd == null) continue;
                        int type = -1;
                        String label = "";
                        try {
                            Object tObj = cmd.getClass().getMethod("getCommandType").invoke(cmd);
                            if (tObj instanceof Number) type = ((Number) tObj).intValue();
                        } catch (Throwable ignored) {}
                        try {
                            Object lObj = cmd.getClass().getMethod("getLabel").invoke(cmd);
                            if (lObj != null) label = String.valueOf(lObj).toLowerCase(Locale.ROOT);
                        } catch (Throwable ignored) {}

                        int score = 0;
                        if (accept) {
                            if (type == 4) score = 100; // OK
                            else if (label.equals("ok") || label.contains("đồng ý") || label.contains("gửi") || label.contains("send") || label.contains("chọn")) score = 90;
                            else if (type == 8 || type == 1) score = 70; // ITEM / SCREEN
                        } else {
                            if (type == 3) score = 100; // CANCEL
                            else if (type == 2 || type == 7) score = 95; // BACK / EXIT
                            else if (label.contains("hủy") || label.contains("huy") || label.contains("cancel") || label.contains("back") || label.contains("thoát")) score = 90;
                        }
                        if (score > bestScore) {
                            bestScore = score;
                            chosen = cmd;
                        }
                    }
                    if (chosen == null && !accept) {
                        chosen = cmdsVec.elementAt(0);
                    }
                    if (chosen != null) {
                        Method mAction = listener.getClass().getMethod("commandAction", chosen.getClass(), displayableCls);
                        mAction.setAccessible(true);
                        mAction.invoke(listener, chosen, curDisp);
                        invokedCmd = true;
                        System.out.println("[BRIDGE] Invoked LCDUI " + (accept ? "OK" : "CANCEL") + " command on " + curDisp.getClass().getSimpleName());
                    }
                }
            } catch (Throwable t) {
                System.out.println("[BRIDGE] handleLcduiScreenAction cmd note: " + t);
            }

            if (invokedCmd) {
                try { Thread.sleep(120); } catch (InterruptedException ignored) {}
            }
            // Guarantee we return to DragonBoy Canvas if the command listener didn't switch Display back
            try {
                Object curNow = display.getClass().getMethod("getCurrent").invoke(display);
                if (curNow != null && curNow != canvas) {
                    display.getClass().getMethod("setCurrent", displayableCls).invoke(display, canvas);
                }
            } catch (Throwable ignored) {}
            lcduiStuckSinceMs = 0L;
            repaintDisplay();
            return true;
        } catch (Throwable t) {
            System.out.println("[BRIDGE] handleLcduiScreenAction error: " + t);
            return false;
        }
    }

    private static String extractDialogText(Object obj) {
        if (obj == null) return "";
        StringBuilder textSb = new StringBuilder();
        try {
            for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                Field[] fs = c.getDeclaredFields();
                for (int i = 0; i < fs.length; i++) {
                    Field f = fs[i];
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    f.setAccessible(true);
                    if (f.getType().equals(String[].class)) {
                        Object val = f.get(obj);
                        if (val instanceof String[]) {
                            String[] arr = (String[]) val;
                            for (int j = 0; j < arr.length; j++) {
                                if (arr[j] != null) textSb.append(' ').append(arr[j]);
                            }
                        }
                    } else if (f.getType().equals(String.class)) {
                        Object val = f.get(obj);
                        if (val != null) textSb.append(' ').append(String.valueOf(val));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return textSb.toString().replace('\n', ' ').trim();
    }

    // Safely inspect the ACTIVE DragonBoy dialog (nro.cr.a : nro.bR) and auto-dismiss "Đã có bản cập nhật mới"
    // by selecting "Không". Never read stale text from the permanent nro.aP singleton or non-dialog screens.
    public static boolean maybeAutoDismissUpdateDialog() {
        long now = System.currentTimeMillis();
        if (now - lastUpdateDismissMs < 4000L) return false;
        try {
            Class<?> clsCr = getGameClass("nro.cr");
            if (clsCr == null) return false;
            Field fCurDlg = getTypedFieldByTypeName(clsCr, "a", "nro.bR");
            Object dlg = (fCurDlg != null) ? fCurDlg.get(null) : null;
            if (dlg == null) return false;

            String txt = extractDialogText(dlg);
            String lower = txt.toLowerCase(Locale.ROOT);
            if (lower.contains("cập nhật") || lower.contains("cap nhat") || lower.contains("update")) {
                lastUpdateDismissMs = now;
                System.out.println("[WATCHDOG] Auto-dismissing active update dialog ('Không'): " + txt);
                Method mcL = getTypedMethod(clsCr, "cL", true, void.class);
                if (mcL != null) mcL.invoke(null);
                Thread.sleep(150);
                // Only send fallback click on "Không" if the active dialog is genuinely still open
                if (fCurDlg.get(null) != null) {
                    dispatchPointerEvent(162, 318, "pointerPressed");
                    Thread.sleep(80);
                    dispatchPointerEvent(162, 318, "pointerReleased");
                }
                repaintDisplay();
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static void dismissDialog() {
        try {
            maybeAutoDismissUpdateDialog();
            Class<?> clsCr = getGameClass("nro.cr");
            if (clsCr != null) {
                Method mcL = getTypedMethod(clsCr, "cL", true, void.class);
                if (mcL != null) mcL.invoke(null);
            }
            // Cancel and dismiss any native LCDUI TextBox / Form / List taking over the Display
            if (getNonCanvasLcduiContext() != null) {
                handleLcduiScreenAction(false);
            }
        } catch (Throwable ignored) {}
    }

    private static volatile boolean everLoadedMidlet = false;
    private static final AtomicBoolean jvmRestartScheduled = new AtomicBoolean(false);

    private static void runCleanJvmRestart() {
        try {
            Thread.sleep(1200);
        } catch (InterruptedException ignored) {}
        if (Boolean.getBoolean("nro.bridge.no_exit")) {
            System.out.println("[BRIDGE] nro.bridge.no_exit=true; skipping System.exit(1).");
            jvmRestartScheduled.set(false);
            return;
        }
        System.out.println("[BRIDGE] Exiting JVM cleanly so Supervisor starts a fresh MicroEmulator instance.");
        System.out.flush();
        System.exit(1);
    }

    private static boolean scheduleCleanJvmRestart() {
        if (jvmRestartScheduled.compareAndSet(false, true)) {
            System.out.println("[BRIDGE] MIDlet exited via notifyDestroyed() back to Launcher; scheduling clean JVM restart in 1.2s...");
            Thread t = new Thread(
                new GameBridgeAgent(TASK_JVM_RESTART, null, null, null, 0, false, null, -1, null),
                "NRO-Bridge-Restart"
            );
            t.setDaemon(true);
            t.start();
        }
        return true;
    }

    // Check if the game MIDlet (nro.hero68) has started and left MicroEmulator's Launcher screen
    public static boolean isMidletLoaded() {
        boolean microEmuPresent = false;
        try {
            Class<?> mbCls = Class.forName("org.microemu.MIDletBridge", false, ClassLoader.getSystemClassLoader());
            microEmuPresent = true;
            Method mGetCur = mbCls.getMethod("getCurrentMIDlet");
            Object cur = mGetCur.invoke(null);
            if (cur != null) {
                if (cur.getClass().getName().endsWith("Launcher")) {
                    cachedClassLoader = null;
                    return false;
                }
                everLoadedMidlet = true;
                return true;
            }
            Method mGetCtx = mbCls.getMethod("getMIDletContext");
            Object ctx = mGetCtx.invoke(null);
            if (ctx == null) {
                cachedClassLoader = null;
                return false;
            }
            Method mIsLauncher = ctx.getClass().getMethod("isLauncher");
            if (Boolean.TRUE.equals(mIsLauncher.invoke(ctx))) {
                cachedClassLoader = null;
                return false;
            }
            everLoadedMidlet = true;
            return true;
        } catch (Throwable ignored) {}
        if (microEmuPresent) {
            return false;
        }
        try {
            Class<?> clsCr = getGameClass("nro.cr");
            if (clsCr != null) {
                Field fA = getTypedFieldByTypeName(clsCr, "a", "nro.cr");
                if (fA != null && fA.get(null) != null) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static volatile long lastLaunchAttemptMs = 0L;
    private static volatile long firstLauncherSeenMs = 0L;
    private static volatile long launchInProgressSinceMs = 0L;
    private static final AtomicBoolean launchInProgress = new AtomicBoolean(false);
    private static volatile int launchAttempts = 0;
    private static volatile boolean startupErrorDetected = false;

    private static boolean containsErrorText(Component comp) {
        if (comp == null) return false;
        try {
            if (comp instanceof java.awt.Dialog) {
                String title = ((java.awt.Dialog) comp).getTitle();
                if (title != null && title.toLowerCase(Locale.ROOT).contains("unable to start")) {
                    return true;
                }
            }
            String text = null;
            if (comp instanceof javax.swing.JLabel) {
                text = ((javax.swing.JLabel) comp).getText();
            } else if (comp instanceof java.awt.Label) {
                text = ((java.awt.Label) comp).getText();
            } else if (comp instanceof javax.swing.text.JTextComponent) {
                text = ((javax.swing.text.JTextComponent) comp).getText();
            } else if (comp instanceof java.awt.TextComponent) {
                text = ((java.awt.TextComponent) comp).getText();
            }
            if (text != null) {
                String low = text.toLowerCase(Locale.ROOT);
                if (low.contains("unable to start") ||
                    low.contains("nullpointerexception") ||
                    low.contains("nro.hero68.startapp") ||
                    low.contains("classnotfoundexception") ||
                    low.contains("noclassdeffounderror")) {
                    return true;
                }
            }
            if (comp instanceof Container) {
                Component[] children = ((Container) comp).getComponents();
                for (int i = 0; i < children.length; i++) {
                    if (containsErrorText(children[i])) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // Detect MicroEmulator's modal Swing "Unable to start MIDlet, java.lang.NullPointerException" dialog
    public static boolean hasSwingStartupErrorDialog() {
        try {
            Window[] windows = Window.getWindows();
            for (int i = 0; i < windows.length; i++) {
                Window w = windows[i];
                if (w != null && w.isShowing() && (w instanceof java.awt.Dialog) && containsErrorText(w)) {
                    startupErrorDetected = true;
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // Automatically launch the selected MIDlet if MicroEmulator has finished booting into the Launcher screen
    public static synchronized boolean autoLaunchMidletIfNeeded() {
        try {
            if (hasSwingStartupErrorDialog()) {
                launchInProgress.set(false);
                System.out.println("[BRIDGE] Detected modal 'Unable to start MIDlet' dialog; triggering clean JVM restart...");
                scheduleCleanJvmRestart();
                return false;
            }
            if (isMidletLoaded()) {
                launchInProgress.set(false);
                firstLauncherSeenMs = 0L;
                return true;
            }
            long now = System.currentTimeMillis();
            if (launchInProgress.get()) {
                if (now - launchInProgressSinceMs < 15000L) {
                    return false;
                }
                System.out.println("[BRIDGE] Previous EDT initMIDlet attempt exceeded 15s; clearing in-progress guard.");
                launchInProgress.set(false);
            }
            if (!isDeviceReady()) return false;
            // Ensure at least one showing AWT/Swing window exists before calling initMIDlet(true)
            boolean anyWindowShowing = false;
            try {
                Window[] ws = Window.getWindows();
                for (int i = 0; i < ws.length; i++) {
                    if (ws[i] != null && ws[i].isShowing()) {
                        anyWindowShowing = true;
                        break;
                    }
                }
            } catch (Throwable ignored) {}
            if (!anyWindowShowing) return false;

            if (lastLaunchAttemptMs > 0L && (now - lastLaunchAttemptMs < 8000L)) return false;

            final Class<?> mbCls = Class.forName("org.microemu.MIDletBridge", false, ClassLoader.getSystemClassLoader());
            final Method mGetCur = mbCls.getMethod("getCurrentMIDlet");
            Method mGetCtx = mbCls.getMethod("getMIDletContext");
            if (mGetCtx.invoke(null) == null) return false;

            Object cur = mGetCur.invoke(null);
            if (cur != null && cur.getClass().getName().endsWith("Launcher")) {
                // DragonBoy static singletons (nro.cr/nro.br/nro.hero68) cannot be cleanly re-initialized
                // inside MicroEmulator's reused MIDletClassLoader after notifyDestroyed(); trigger a clean JVM restart.
                if (everLoadedMidlet || launchAttempts >= 3) {
                    lastLaunchAttemptMs = now;
                    cachedClassLoader = null;
                    System.out.println("[BRIDGE] Launcher Start screen stuck/post-session (attempts=" + launchAttempts + ", everLoaded=" + everLoadedMidlet + "); restarting JVM cleanly...");
                    scheduleCleanJvmRestart();
                    return false;
                }

                // Wait briefly after Launcher first appears so Main.main() finishes initializing Swing/Device state
                if (firstLauncherSeenMs == 0L) {
                    firstLauncherSeenMs = now;
                    return false;
                }
                if (now - firstLauncherSeenMs < 1500L) {
                    return false;
                }

                Field fMenu = cur.getClass().getDeclaredField("menuList");
                fMenu.setAccessible(true);
                Object menuList = fMenu.get(cur);
                if (menuList == null) return false;

                // Ensure the first MIDlet entry is selected so getSelectedMidletEntry() never stays null
                Method mGetEntry = cur.getClass().getMethod("getSelectedMidletEntry");
                Object entry = mGetEntry.invoke(cur);
                if (entry == null) {
                    try {
                        Object szObj = menuList.getClass().getMethod("size").invoke(menuList);
                        if (szObj instanceof Number && ((Number) szObj).intValue() > 0) {
                            menuList.getClass().getMethod("setSelectedIndex", int.class, boolean.class).invoke(menuList, Integer.valueOf(0), Boolean.TRUE);
                            entry = mGetEntry.invoke(cur);
                        }
                    } catch (Throwable ignored) {}
                }
                if (entry == null) return false;

                Field fCommon = cur.getClass().getDeclaredField("common");
                fCommon.setAccessible(true);
                final Object common = fCommon.get(cur);
                if (common == null) return false;

                Class<?> commonIface = Class.forName("org.microemu.app.CommonInterface", false, ClassLoader.getSystemClassLoader());
                final Method mInit = commonIface.getMethod("initMIDlet", boolean.class);
                if (!launchInProgress.compareAndSet(false, true)) {
                    return false;
                }
                launchInProgressSinceMs = now;
                lastLaunchAttemptMs = now;

                // Dispatch initMIDlet(true) on the Swing EDT instead of arbitrary HTTP worker threads
                // to prevent MIDletBridge/Display NullPointerExceptions during nro.hero68.startApp() -> nro.br.a().
                // Re-verify Launcher state and clear midletClassOrUrl strictly on the EDT right before launching.
                try {
                    javax.swing.SwingUtilities.invokeLater(new Runnable() {
                        public void run() {
                            try {
                                if (isMidletLoaded() || hasSwingStartupErrorDialog() || jvmRestartScheduled.get()) {
                                    return;
                                }
                                Object curNow = mGetCur.invoke(null);
                                if (curNow == null || !curNow.getClass().getName().endsWith("Launcher")) {
                                    return;
                                }
                                Method mGetEntryNow = curNow.getClass().getMethod("getSelectedMidletEntry");
                                if (mGetEntryNow.invoke(curNow) == null) {
                                    return;
                                }
                                Field fUrl = getTypedField(common.getClass(), "midletClassOrUrl", String.class);
                                if (fUrl != null && fUrl.get(common) != null) {
                                    fUrl.set(common, null);
                                }
                                cachedClassLoader = null;
                                launchAttempts++;
                                mInit.invoke(common, Boolean.TRUE);
                                System.out.println("[BRIDGE] Auto-launched MIDlet from MicroEmulator Launcher on EDT (attempt #" + launchAttempts + ")!");
                            } catch (Throwable invokeErr) {
                                startupErrorDetected = true;
                                System.out.println("[BRIDGE] EDT initMIDlet failed; restarting JVM cleanly: " + invokeErr);
                                scheduleCleanJvmRestart();
                            } finally {
                                launchInProgress.set(false);
                            }
                        }
                    });
                } catch (Throwable schedErr) {
                    launchInProgress.set(false);
                    throw schedErr;
                }
                return true;
            }
        } catch (Throwable t) {
            System.out.println("[BRIDGE] autoLaunchMidletIfNeeded note: " + t);
        }
        return false;
    }

    private static Object getDisplayAccess() {
        try {
            Class<?> mbCls = Class.forName("org.microemu.MIDletBridge", false, ClassLoader.getSystemClassLoader());
            Method mGetAccess = mbCls.getMethod("getMIDletAccess");
            Object ma = mGetAccess.invoke(null);
            if (ma == null) return null;
            Method mGetDisp = ma.getClass().getMethod("getDisplayAccess");
            mGetDisp.setAccessible(true);
            return mGetDisp.invoke(ma);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void repaintDisplay() {
        try {
            Object da = getDisplayAccess();
            if (da != null) {
                Method mRepaint = da.getClass().getMethod("repaint");
                mRepaint.setAccessible(true);
                mRepaint.invoke(da);
            }
        } catch (Throwable ignored) {}
        try {
            if (cachedCanvasComp != null) {
                cachedCanvasComp.repaint();
            }
        } catch (Throwable ignored) {}
    }

    public static int mapKeyToJ2meCode(String rawKey) {
        if (rawKey == null) return 0;
        if (" ".equals(rawKey)) return 32;
        String k = rawKey.trim();
        String lower = k.toLowerCase(Locale.ROOT);
        if ("up".equals(lower) || "arrowup".equals(lower)) return -1;
        if ("down".equals(lower) || "arrowdown".equals(lower)) return -2;
        if ("left".equals(lower) || "arrowleft".equals(lower)) return -3;
        if ("right".equals(lower) || "arrowright".equals(lower)) return -4;
        if ("ok".equals(lower) || "select".equals(lower) || "return".equals(lower) || "enter".equals(lower) || "kp_enter".equals(lower)) return -5;
        if ("f1".equals(lower) || "soft1".equals(lower) || "escape".equals(lower)) return -6;
        if ("f2".equals(lower) || "soft2".equals(lower)) return -7;
        if ("backspace".equals(lower) || "clear".equals(lower) || "delete".equals(lower)) return -8;
        if ("star".equals(lower) || "asterisk".equals(lower) || "*".equals(k)) return 42;
        if ("hash".equals(lower) || "numbersign".equals(lower) || "pound".equals(lower) || "#".equals(k)) return 35;
        if ("space".equals(lower) || "kp_space".equals(lower)) return 32;
        if ("tab".equals(lower)) return 9;
        if (k.length() == 1) {
            return (int) k.charAt(0);
        }
        return 0;
    }

    private static synchronized void startInputReaperThread() {
        if (inputReaperThread != null && inputReaperThread.isAlive()) return;
        inputReaperThread = new Thread(
            new GameBridgeAgent(TASK_INPUT_REAPER, null, null, null, 0, false, null, -1, null),
            "NRO-Input-Reaper"
        );
        inputReaperThread.setDaemon(true);
        inputReaperThread.start();
    }

    private static void runInputReaperLoop() {
        while (running) {
            try {
                synchronized (inputStateLock) {
                    while (running && heldKeys.isEmpty() && !pointerHeld) {
                        inputStateLock.wait();
                    }
                    if (!running) break;
                    inputStateLock.wait(500L);
                }
                if (!running) break;

                long now = System.currentTimeMillis();
                List<Integer> expiredKeys = null;
                boolean releasePtr = false;
                int ptrX = 120;
                int ptrY = 180;

                synchronized (inputStateLock) {
                    for (Map.Entry<Integer, Long> entry : heldKeys.entrySet()) {
                        Long ts = entry.getValue();
                        if (ts == null || now - ts.longValue() > INPUT_HOLD_TIMEOUT_MS) {
                            if (expiredKeys == null) expiredKeys = new ArrayList<Integer>();
                            expiredKeys.add(entry.getKey());
                        }
                    }
                    if (expiredKeys != null) {
                        for (int i = 0; i < expiredKeys.size(); i++) {
                            heldKeys.remove(expiredKeys.get(i));
                        }
                    }
                    if (pointerHeld && (now - lastPointerTouchMs > INPUT_HOLD_TIMEOUT_MS)) {
                        pointerHeld = false;
                        releasePtr = true;
                        ptrX = lastPointerX;
                        ptrY = lastPointerY;
                    }
                }

                if (expiredKeys != null && isMidletLoaded()) {
                    for (int i = 0; i < expiredKeys.size(); i++) {
                        dispatchKeyEvent(expiredKeys.get(i).intValue(), false);
                    }
                }
                if (releasePtr && isMidletLoaded()) {
                    dispatchPointerEvent(ptrX, ptrY, "pointerReleased");
                }
            } catch (InterruptedException ie) {
                if (!running) break;
            } catch (Throwable ignored) {}
        }
    }

    private static boolean dispatchKeyEvent(int keyCode, boolean pressed) {
        try {
            // Handle softkeys on native LCDUI screens (TextBox "Hủy"/"OK", Form, List, Alert)
            if (pressed && getNonCanvasLcduiContext() != null) {
                if (keyCode == -6) { // F1 / Escape / Left Softkey -> Hủy
                    return handleLcduiScreenAction(false);
                }
                if (keyCode == -7) { // F2 / Right Softkey -> OK
                    return handleLcduiScreenAction(true);
                }
            }
            boolean delivered = false;
            String methodName = pressed ? "keyPressed" : "keyReleased";
            Object da = getDisplayAccess();
            if (da != null) {
                Method m = da.getClass().getMethod(methodName, int.class);
                m.setAccessible(true);
                m.invoke(da, Integer.valueOf(keyCode));
                delivered = true;
            }

            if (!delivered) {
                Class<?> clsCr = getGameClass("nro.cr");
                if (clsCr != null) {
                    Field fCanvas = getTypedFieldByTypeName(clsCr, "a", "nro.cr");
                    Object canvas = (fCanvas != null) ? fCanvas.get(null) : null;
                    if (canvas != null) {
                        Method m = getTypedMethod(clsCr, methodName, false, void.class, int.class);
                        if (m != null) {
                            m.invoke(canvas, Integer.valueOf(keyCode));
                            delivered = true;
                        }
                    }
                }
            }

            repaintDisplay();
            return delivered;
        } catch (Throwable t) {
            System.out.println("[BRIDGE] dispatchKeyEvent error (" + keyCode + ", " + pressed + "): " + t);
            return false;
        }
    }

    private static boolean dispatchPointerEvent(int x, int y, String methodName) {
        try {
            // MicroEmulator headless LCDUI TextBox/Form/List ignores canvas clicks on "Hủy" / "OK" softkeys.
            // Intercept clicks on the bottom softkey region and invoke the corresponding Command directly.
            if ("pointerPressed".equals(methodName) && getNonCanvasLcduiContext() != null) {
                if (y >= 185 && x <= 105) {
                    return handleLcduiScreenAction(false);
                }
                if (y >= 185 && x >= 135) {
                    return handleLcduiScreenAction(true);
                }
            }
            boolean delivered = false;
            Object da = getDisplayAccess();
            if (da != null) {
                Method m = da.getClass().getMethod(methodName, int.class, int.class);
                m.setAccessible(true);
                m.invoke(da, Integer.valueOf(x), Integer.valueOf(y));
                delivered = true;
            }

            if (!delivered) {
                Class<?> clsCr = getGameClass("nro.cr");
                if (clsCr != null) {
                    Field fCanvas = getTypedFieldByTypeName(clsCr, "a", "nro.cr");
                    Object canvas = (fCanvas != null) ? fCanvas.get(null) : null;
                    if (canvas != null) {
                        Method m = getTypedMethod(clsCr, methodName, false, void.class, int.class, int.class);
                        if (m != null) {
                            m.invoke(canvas, Integer.valueOf(x), Integer.valueOf(y));
                            delivered = true;
                        }
                    }
                }
            }

            repaintDisplay();
            return delivered;
        } catch (Throwable t) {
            System.out.println("[BRIDGE] dispatchPointerEvent error (" + methodName + " " + x + "," + y + "): " + t);
            return false;
        }
    }

    public static boolean sendKeyDown(String rawKey) {
        try {
            int keyCode = mapKeyToJ2meCode(rawKey);
            if (keyCode == 0) return false;

            if (!isMidletLoaded()) {
                if (keyCode == -5 || keyCode == -7 || keyCode == 32 || keyCode == 53) {
                    autoLaunchMidletIfNeeded();
                }
                return true;
            }

            Integer codeObj = Integer.valueOf(keyCode);
            long now = System.currentTimeMillis();
            boolean alreadyHeld;
            synchronized (inputStateLock) {
                alreadyHeld = heldKeys.containsKey(codeObj);
                heldKeys.put(codeObj, Long.valueOf(now));
                inputStateLock.notifyAll();
            }

            if (alreadyHeld) {
                return true;
            }
            boolean ok = dispatchKeyEvent(keyCode, true);
            if (!ok) {
                synchronized (inputStateLock) {
                    heldKeys.remove(codeObj);
                    inputStateLock.notifyAll();
                }
            }
            return ok;
        } catch (Throwable t) {
            System.out.println("[BRIDGE] sendKeyDown error for [" + rawKey + "]: " + t);
            return false;
        }
    }

    public static boolean sendKeyUp(String rawKey) {
        try {
            int keyCode = mapKeyToJ2meCode(rawKey);
            if (keyCode == 0) return false;

            synchronized (inputStateLock) {
                heldKeys.remove(Integer.valueOf(keyCode));
                inputStateLock.notifyAll();
            }

            if (!isMidletLoaded()) {
                return true;
            }
            return dispatchKeyEvent(keyCode, false);
        } catch (Throwable t) {
            System.out.println("[BRIDGE] sendKeyUp error for [" + rawKey + "]: " + t);
            return false;
        }
    }

    public static boolean sendPointerDown(int x, int y) {
        try {
            int cx = Math.max(0, Math.min(239, x));
            int cy = Math.max(0, Math.min(359, y));

            if (!isMidletLoaded()) {
                autoLaunchMidletIfNeeded();
                return true;
            }

            boolean prevHeld = false;
            int prevX = 120;
            int prevY = 180;
            synchronized (inputStateLock) {
                if (pointerHeld) {
                    prevHeld = true;
                    prevX = lastPointerX;
                    prevY = lastPointerY;
                }
                pointerHeld = true;
                lastPointerX = cx;
                lastPointerY = cy;
                lastPointerTouchMs = System.currentTimeMillis();
                inputStateLock.notifyAll();
            }

            if (prevHeld) {
                dispatchPointerEvent(prevX, prevY, "pointerReleased");
            }
            boolean ok = dispatchPointerEvent(cx, cy, "pointerPressed");
            if (!ok) {
                synchronized (inputStateLock) {
                    pointerHeld = false;
                    inputStateLock.notifyAll();
                }
            }
            return ok;
        } catch (Throwable t) {
            System.out.println("[BRIDGE] sendPointerDown error (" + x + "," + y + "): " + t);
            return false;
        }
    }

    public static boolean sendPointerDrag(int x, int y) {
        try {
            int cx = Math.max(0, Math.min(239, x));
            int cy = Math.max(0, Math.min(359, y));

            if (!isMidletLoaded()) {
                return true;
            }

            boolean needPress = false;
            synchronized (inputStateLock) {
                if (!pointerHeld) {
                    pointerHeld = true;
                    needPress = true;
                }
                lastPointerX = cx;
                lastPointerY = cy;
                lastPointerTouchMs = System.currentTimeMillis();
                inputStateLock.notifyAll();
            }

            if (needPress) {
                dispatchPointerEvent(cx, cy, "pointerPressed");
            }
            return dispatchPointerEvent(cx, cy, "pointerDragged");
        } catch (Throwable t) {
            System.out.println("[BRIDGE] sendPointerDrag error (" + x + "," + y + "): " + t);
            return false;
        }
    }

    public static boolean sendPointerUp(int x, int y) {
        try {
            int cx = Math.max(0, Math.min(239, x));
            int cy = Math.max(0, Math.min(359, y));

            synchronized (inputStateLock) {
                pointerHeld = false;
                lastPointerX = cx;
                lastPointerY = cy;
                inputStateLock.notifyAll();
            }

            if (!isMidletLoaded()) {
                return true;
            }
            return dispatchPointerEvent(cx, cy, "pointerReleased");
        } catch (Throwable t) {
            System.out.println("[BRIDGE] sendPointerUp error (" + x + "," + y + "): " + t);
            return false;
        }
    }

    public static void releaseAllInputs() {
        List<Integer> keysToRelease = null;
        boolean releasePtr = false;
        int ptrX = 120;
        int ptrY = 180;
        synchronized (inputStateLock) {
            if (!heldKeys.isEmpty()) {
                keysToRelease = new ArrayList<Integer>(heldKeys.keySet());
                heldKeys.clear();
            }
            if (pointerHeld) {
                pointerHeld = false;
                releasePtr = true;
                ptrX = lastPointerX;
                ptrY = lastPointerY;
            }
            inputStateLock.notifyAll();
        }
        if (!isMidletLoaded()) return;
        if (keysToRelease != null) {
            for (int i = 0; i < keysToRelease.size(); i++) {
                dispatchKeyEvent(keysToRelease.get(i).intValue(), false);
            }
        }
        if (releasePtr) {
            dispatchPointerEvent(ptrX, ptrY, "pointerReleased");
        }
    }

    // Dispatch a J2ME key press & release directly into MicroEmulator / DragonBoy Canvas
    public static boolean sendKey(String rawKey) {
        try {
            int keyCode = mapKeyToJ2meCode(rawKey);
            if (keyCode == 0) return false;

            if (!isMidletLoaded()) {
                if (keyCode == -5 || keyCode == -7 || keyCode == 32 || keyCode == 53) {
                    autoLaunchMidletIfNeeded();
                }
                return true;
            }

            synchronized (inputStateLock) {
                heldKeys.remove(Integer.valueOf(keyCode));
                inputStateLock.notifyAll();
            }
            boolean delivered = dispatchKeyEvent(keyCode, true);
            Thread.sleep(35);
            if (dispatchKeyEvent(keyCode, false)) {
                delivered = true;
            }
            return delivered;
        } catch (Throwable t) {
            System.out.println("[BRIDGE] sendKey error for [" + rawKey + "]: " + t);
            return false;
        }
    }

    // Dispatch a 240x360 pointer touch/click directly into MicroEmulator / DragonBoy Canvas
    public static boolean sendPointerClick(int x, int y) {
        try {
            int cx = Math.max(0, Math.min(239, x));
            int cy = Math.max(0, Math.min(359, y));

            if (!isMidletLoaded()) {
                autoLaunchMidletIfNeeded();
                return true;
            }

            synchronized (inputStateLock) {
                pointerHeld = false;
                lastPointerX = cx;
                lastPointerY = cy;
                inputStateLock.notifyAll();
            }
            boolean delivered = dispatchPointerEvent(cx, cy, "pointerPressed");
            Thread.sleep(40);
            if (dispatchPointerEvent(cx, cy, "pointerReleased")) {
                delivered = true;
            }
            return delivered;
        } catch (Throwable t) {
            System.out.println("[BRIDGE] sendPointerClick error (" + x + "," + y + "): " + t);
            return false;
        }
    }

    // Locate the currently focused or target TField (nro.au) in DragonBoy
    private static Object findTargetTField(String fieldHint) {
        try {
            Class<?> clsCr = getGameClass("nro.cr");
            Class<?> clsCJ = getGameClass("nro.cJ");
            Class<?> clsCk = getGameClass("nro.ck");
            Class<?> clsBR = getGameClass("nro.bR");
            Class<?> clsAu = getGameClass("nro.au");
            if (clsCr == null || clsAu == null) return null;

            String hint = (fieldHint != null) ? fieldHint.trim().toLowerCase(Locale.ROOT) : "";

            // 1. Explicit hint for LoginScr user / pass (in nro.cJ: e = user, b = pass; in nro.au: bs = isFocus)
            if (("user".equals(hint) || "pass".equals(hint)) && clsCJ != null) {
                Field fLoginScr = getTypedFieldByTypeName(clsCr, "a", "nro.cJ");
                Object loginScr = (fLoginScr != null) ? fLoginScr.get(null) : null;
                if (loginScr != null) {
                    Field fUser = getTypedFieldByTypeName(clsCJ, "e", "nro.au");
                    Field fPass = getTypedFieldByTypeName(clsCJ, "b", "nro.au");
                    Object tfUser = (fUser != null) ? fUser.get(loginScr) : null;
                    Object tfPass = (fPass != null) ? fPass.get(loginScr) : null;
                    Field fFocus = getTypedField(clsAu, "bs", boolean.class);
                    if ("user".equals(hint) && tfUser != null) {
                        if (fFocus != null) {
                            fFocus.setBoolean(tfUser, true);
                            if (tfPass != null) fFocus.setBoolean(tfPass, false);
                        }
                        return tfUser;
                    }
                    if ("pass".equals(hint) && tfPass != null) {
                        if (fFocus != null) {
                            fFocus.setBoolean(tfPass, true);
                            if (tfUser != null) fFocus.setBoolean(tfUser, false);
                        }
                        return tfPass;
                    }
                }
            }

            // 2. Check if InputDlg (nro.cr.a of type nro.ck) is currently open as active dialog (nro.cr.a of type nro.Z)
            if (clsCk != null) {
                Field fInputDlg = getTypedFieldByTypeName(clsCr, "a", "nro.ck");
                Field fCurDlg = getTypedFieldByTypeName(clsCr, "a", "nro.Z");
                Object inputDlg = (fInputDlg != null) ? fInputDlg.get(null) : null;
                Object curDlg = (fCurDlg != null) ? fCurDlg.get(null) : null;
                if (inputDlg != null && inputDlg == curDlg) {
                    Field fTf = getTypedFieldByTypeName(clsCk, "a", "nro.au");
                    if (fTf != null) {
                        Object tf = fTf.get(inputDlg);
                        if (tf != null) return tf;
                    }
                }
            }

            // 3. Check if ChatTextField (nro.bR) is open
            if (clsBR != null) {
                Field fChat = getTypedFieldByTypeName(clsCr, "a", "nro.bR");
                Object chatInst = (fChat != null) ? fChat.get(null) : null;
                if (chatInst == null) {
                    Field fStaticChat = getTypedFieldByTypeName(clsBR, "a", "nro.bR");
                    if (fStaticChat != null) chatInst = fStaticChat.get(null);
                }
                if (chatInst != null) {
                    Field fShow = getTypedField(clsBR, "bf", boolean.class);
                    if (fShow != null && fShow.getBoolean(chatInst)) {
                        Field fTf = getTypedFieldByTypeName(clsBR, "a", "nro.au");
                        if (fTf != null) {
                            Object tf = fTf.get(chatInst);
                            if (tf != null) return tf;
                        }
                    }
                }
            }

            // 4. Check LoginScr (nro.cJ) TFields (e = user, b = pass; bs = isFocus)
            if (clsCJ != null) {
                Field fLoginScr = getTypedFieldByTypeName(clsCr, "a", "nro.cJ");
                Object loginScr = (fLoginScr != null) ? fLoginScr.get(null) : null;
                if (loginScr != null) {
                    Field fUser = getTypedFieldByTypeName(clsCJ, "e", "nro.au");
                    Field fPass = getTypedFieldByTypeName(clsCJ, "b", "nro.au");
                    Object tfUser = (fUser != null) ? fUser.get(loginScr) : null;
                    Object tfPass = (fPass != null) ? fPass.get(loginScr) : null;
                    Field fFocus = getTypedField(clsAu, "bs", boolean.class);
                    if (fFocus != null) {
                        if (tfPass != null && fFocus.getBoolean(tfPass)) return tfPass;
                        if (tfUser != null && fFocus.getBoolean(tfUser)) return tfUser;
                    }
                    if (tfUser != null) return tfUser;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // Set text directly into the active J2ME InputMethod or DragonBoy TField (nro.au)
    public static boolean sendTextInput(String text, String fieldHint, String submit) {
        if (text == null) text = "";
        boolean handled = false;
        try {
            // 1. Try setting DragonBoy's TField (nro.au) directly
            Object tf = findTargetTField(fieldHint);
            if (tf != null) {
                Method mSetText = getTypedMethod(tf.getClass(), "t", false, void.class, String.class);
                if (mSetText != null) {
                    mSetText.invoke(tf, text);
                    handled = true;
                }
            }

            // 2. Also try MicroEmulator's J2SEInputMethod.clipboardPaste if a native LCDUI TextBox is active
            try {
                Class<?> dfCls = Class.forName("org.microemu.device.DeviceFactory", false, ClassLoader.getSystemClassLoader());
                Object dev = dfCls.getMethod("getDevice").invoke(null);
                if (dev != null) {
                    Object im = dev.getClass().getMethod("getInputMethod").invoke(dev);
                    if (im != null) {
                        Field fListener = im.getClass().getSuperclass().getDeclaredField("inputMethodListener");
                        fListener.setAccessible(true);
                        if (fListener.get(im) != null) {
                            Method mPaste = im.getClass().getMethod("clipboardPaste", String.class);
                            mPaste.invoke(im, text);
                            handled = true;
                        }
                    }
                }
            } catch (Throwable ignored) {}

            if (submit != null) {
                String sub = submit.trim().toLowerCase(Locale.ROOT);
                if ("f2".equals(sub)) {
                    Thread.sleep(40);
                    sendKey("f2");
                } else if ("enter".equals(sub) || "return".equals(sub) || "ok".equals(sub)) {
                    Thread.sleep(40);
                    sendKey("enter");
                }
            }
            repaintDisplay();
        } catch (Throwable t) {
            System.out.println("[BRIDGE] sendTextInput error: " + t);
        }
        return handled;
    }

    public static boolean clearActiveText() {
        boolean handled = false;
        try {
            Object tf = findTargetTField(null);
            if (tf != null) {
                Method mSetText = getTypedMethod(tf.getClass(), "t", false, void.class, String.class);
                if (mSetText != null) {
                    mSetText.invoke(tf, "");
                    handled = true;
                }
                Method mClear = getTypedMethod(tf.getClass(), "eh", false, void.class);
                if (mClear != null) {
                    mClear.invoke(tf);
                    handled = true;
                }
            }
            if (handled) {
                sendKey("backspace");
                repaintDisplay();
            }
        } catch (Throwable t) {
            System.out.println("[BRIDGE] clearActiveText error: " + t);
        }
        return handled;
    }

    // Open the Account / Login screen (nro.cJ) directly inside JVM
    public static boolean openAccountDialog() {
        try {
            autoLaunchMidletIfNeeded();
            dismissDialog();
            Class<?> clsE = getGameClass("nro.e");
            Class<?> clsCr = getGameClass("nro.cr");
            Class<?> clsCJ = getGameClass("nro.cJ");
            Class<?> clsAu = getGameClass("nro.au");
            if (clsE != null) {
                Method mH = getTypedMethod(clsE, "h", true, void.class);
                if (mH != null) mH.invoke(null);
            }
            if (clsCr != null && clsCJ != null) {
                Field fLoginScr = getTypedFieldByTypeName(clsCr, "a", "nro.cJ");
                if (fLoginScr != null) {
                    Object loginScr = fLoginScr.get(null);
                    if (loginScr == null) {
                        loginScr = clsCJ.getDeclaredConstructor().newInstance();
                        fLoginScr.set(null, loginScr);
                    }
                    Method mCr = getTypedMethod(clsCJ, "cR", false, void.class);
                    if (mCr != null) mCr.invoke(loginScr);

                    if (clsAu != null) {
                        Field fUser = getTypedFieldByTypeName(clsCJ, "e", "nro.au");
                        Field fPass = getTypedFieldByTypeName(clsCJ, "b", "nro.au");
                        Field fFocus = getTypedField(clsAu, "bs", boolean.class);
                        if (fFocus != null) {
                            Object tfUser = (fUser != null) ? fUser.get(loginScr) : null;
                            Object tfPass = (fPass != null) ? fPass.get(loginScr) : null;
                            if (tfUser != null) fFocus.setBoolean(tfUser, true);
                            if (tfPass != null) fFocus.setBoolean(tfPass, false);
                        }
                    }
                    manualAccountSwitch = true;
                    repaintDisplay();
                    return true;
                }
            }
        } catch (Throwable t) {
            System.out.println("[BRIDGE] openAccountDialog error: " + t);
        }
        return false;
    }

    public static void premain(String agentArgs, Instrumentation inst) {
        try {
            instrumentation = inst;
            System.out.println("[BRIDGE] GameBridgeAgent premain loaded!");
            registerShutdownHook();
            loadAutoFarmState();
            startHttpServer();
            startWatchdogThread();
            startInputReaperThread();
        } catch (Throwable t) {
            System.out.println("[BRIDGE] premain critical error: " + t);
            t.printStackTrace();
        }
    }

    public static void agentmain(String agentArgs, Instrumentation inst) {
        try {
            instrumentation = inst;
            System.out.println("[BRIDGE] GameBridgeAgent agentmain loaded!");
            registerShutdownHook();
            loadAutoFarmState();
            startHttpServer();
            startWatchdogThread();
            startInputReaperThread();
        } catch (Throwable t) {
            System.out.println("[BRIDGE] agentmain critical error: " + t);
            t.printStackTrace();
        }
    }

    private static volatile ClassLoader cachedClassLoader = null;
    private static volatile long lastLoadedClassesScanMs = 0L;

    private static ClassLoader findMidletClassLoader() {
        try {
            Class<?> mbCls = Class.forName("org.microemu.MIDletBridge", false, ClassLoader.getSystemClassLoader());
            Method mGetCur = mbCls.getMethod("getCurrentMIDlet");
            Object cur = mGetCur.invoke(null);
            if (cur != null) {
                if (cur.getClass().getName().endsWith("Launcher")) {
                    cachedClassLoader = null;
                    return null;
                }
                ClassLoader activeCl = cur.getClass().getClassLoader();
                if (activeCl != null) {
                    cachedClassLoader = activeCl;
                    return activeCl;
                }
            }
        } catch (Throwable ignored) {}

        if (cachedClassLoader != null) return cachedClassLoader;
        try {
            ThreadGroup rootGroup = Thread.currentThread().getThreadGroup();
            if (rootGroup != null) {
                while (rootGroup.getParent() != null) {
                    rootGroup = rootGroup.getParent();
                }
                int est = Math.max(rootGroup.activeCount() + 16, 32);
                Thread[] threads = new Thread[est];
                int count = rootGroup.enumerate(threads, true);
                for (int i = 0; i < count; i++) {
                    Thread t = threads[i];
                    if (t == null) continue;
                    ClassLoader cl = t.getContextClassLoader();
                    if (cl != null && cl.getClass().getName().contains("MIDletClassLoader")) {
                        cachedClassLoader = cl;
                        return cl;
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (instrumentation != null) {
            long now = System.currentTimeMillis();
            if (now - lastLoadedClassesScanMs >= 500L) {
                lastLoadedClassesScanMs = now;
                for (Class<?> c : instrumentation.getAllLoadedClasses()) {
                    if (c.getName().startsWith("nro.")) {
                        ClassLoader cl = c.getClassLoader();
                        if (cl != null) {
                            cachedClassLoader = cl;
                            return cl;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static boolean isDeviceReady() {
        try {
            Class<?> dfCls = Class.forName("org.microemu.device.DeviceFactory", false, ClassLoader.getSystemClassLoader());
            Method mGet = dfCls.getMethod("getDevice");
            Object dev = mGet.invoke(null);
            if (dev == null) return false;
            Class<?> devIface = Class.forName("org.microemu.device.Device", false, ClassLoader.getSystemClassLoader());
            Method mDisp = devIface.getMethod("getDeviceDisplay");
            return mDisp.invoke(dev) != null;
        } catch (Throwable ignored) {
            return isMidletLoaded();
        }
    }

    private static void ensureModControllerInitialized() {
        try {
            Class<?> clsF = getGameClass("nro.F");
            if (clsF != null) {
                Method mFa = getTypedMethodByReturnName(clsF, "a", true, "nro.F");
                if (mFa != null) mFa.invoke(null);
            }
        } catch (Throwable ignored) {}
    }

    private static Class<?> getGameClass(String name) {
        if ("nro.F".equals(name) && !isDeviceReady()) {
            return null;
        }
        if (name != null && name.startsWith("nro.") && !isMidletLoaded()) {
            return null;
        }
        ClassLoader cl = findMidletClassLoader();
        if (cl != null) {
            try {
                return Class.forName(name, false, cl);
            } catch (Throwable ignored) {}
        }
        if (instrumentation != null && (cl != null || !name.startsWith("nro."))) {
            for (Class<?> c : instrumentation.getAllLoadedClasses()) {
                if (c.getName().equals(name)) return c;
            }
        }
        try {
            return Class.forName(name, false, ClassLoader.getSystemClassLoader());
        } catch (Throwable ignored) {}
        return null;
    }

    // Type-safe field lookup to handle ProGuard -overloadaggressively field collisions in NRO.jar
    private static Field getTypedField(Class<?> cls, String name, Class<?> expectedType) {
        if (cls == null || name == null || expectedType == null) return null;
        Class<?> cur = cls;
        while (cur != null) {
            Field[] fields = cur.getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                Field f = fields[i];
                if (name.equals(f.getName()) && expectedType.equals(f.getType())) {
                    f.setAccessible(true);
                    return f;
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Field getTypedFieldByTypeName(Class<?> cls, String name, String expectedTypeName) {
        if (cls == null || name == null || expectedTypeName == null) return null;
        Class<?> cur = cls;
        while (cur != null) {
            Field[] fields = cur.getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                Field f = fields[i];
                if (name.equals(f.getName())) {
                    String tName = f.getType().getTypeName();
                    String cName = f.getType().getName();
                    if (expectedTypeName.equals(tName) || expectedTypeName.equals(cName)) {
                        f.setAccessible(true);
                        return f;
                    }
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static boolean paramsMatch(Class<?>[] actual, Class<?>[] expected) {
        int aLen = (actual == null) ? 0 : actual.length;
        int eLen = (expected == null) ? 0 : expected.length;
        if (aLen != eLen) return false;
        for (int i = 0; i < aLen; i++) {
            if (!actual[i].equals(expected[i])) return false;
        }
        return true;
    }

    // Type-and-static-safe method lookup to handle ProGuard -overloadaggressively method collisions in NRO.jar
    private static Method getTypedMethod(Class<?> cls, String name, boolean wantStatic, Class<?> expectedReturnType, Class<?>... paramTypes) {
        if (cls == null || name == null) return null;
        Class<?> cur = cls;
        while (cur != null) {
            Method[] methods = cur.getDeclaredMethods();
            for (int i = 0; i < methods.length; i++) {
                Method m = methods[i];
                if (name.equals(m.getName())
                    && Modifier.isStatic(m.getModifiers()) == wantStatic
                    && (expectedReturnType == null || expectedReturnType.equals(m.getReturnType()))
                    && paramsMatch(m.getParameterTypes(), paramTypes)) {
                    m.setAccessible(true);
                    return m;
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Method getTypedMethodByReturnName(Class<?> cls, String name, boolean wantStatic, String expectedReturnTypeName, Class<?>... paramTypes) {
        if (cls == null || name == null || expectedReturnTypeName == null) return null;
        Class<?> cur = cls;
        while (cur != null) {
            Method[] methods = cur.getDeclaredMethods();
            for (int i = 0; i < methods.length; i++) {
                Method m = methods[i];
                if (name.equals(m.getName())
                    && Modifier.isStatic(m.getModifiers()) == wantStatic
                    && paramsMatch(m.getParameterTypes(), paramTypes)) {
                    String rTypeName = m.getReturnType().getTypeName();
                    String rClassName = m.getReturnType().getName();
                    if (expectedReturnTypeName.equals(rTypeName) || expectedReturnTypeName.equals(rClassName)) {
                        m.setAccessible(true);
                        return m;
                    }
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    // Safely retrieve myCharZ singleton (static field nro.cd m or static nro.cd b())
    private static Object getMyChar() {
        try {
            Class<?> clsCd = getGameClass("nro.cd");
            if (clsCd == null) return null;
            Field fM = getTypedFieldByTypeName(clsCd, "m", "nro.cd");
            if (fM != null) {
                Object c = fM.get(null);
                if (c != null) return c;
            }
            Method mB = getTypedMethodByReturnName(clsCd, "b", true, "nro.cd");
            if (mB != null) {
                Object c = mB.invoke(null);
                if (c != null) return c;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // Safely retrieve myPet singleton (static field nro.cd l or static nro.cd c())
    private static Object getMyPet() {
        try {
            Class<?> clsCd = getGameClass("nro.cd");
            if (clsCd == null) return null;
            Field fL = getTypedFieldByTypeName(clsCd, "l", "nro.cd");
            if (fL != null) {
                Object p = fL.get(null);
                if (p != null) return p;
            }
            Method mC = getTypedMethodByReturnName(clsCd, "c", true, "nro.cd");
            if (mC != null) {
                Object p = mC.invoke(null);
                if (p != null) return p;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String[] resolveModFlagTarget(String cmd) {
        if (cmd == null) return null;
        String c = cmd.trim().toLowerCase(Locale.ROOT);
        if ("ts".equals(c)) return new String[]{"nro.j", "n"};
        if ("tdlt".equals(c)) return new String[]{"nro.p", "z"};
        if ("gb".equals(c)) return new String[]{"nro.A", "J"};
        if ("anhat".equals(c)) return new String[]{"nro.i", "l"};
        if ("locdo".equals(c)) return new String[]{"nro.F", "O"};
        if ("xdh".equals(c)) return new String[]{"nro.E", "N"};
        if ("annguoi".equals(c)) return new String[]{"nro.N", "ag"};
        if ("anquai".equals(c)) return new String[]{"nro.N", "ai"};
        if ("anitem".equals(c)) return new String[]{"nro.N", "aj"};
        if ("alogin".equals(c)) return new String[]{"nro.e", "c"};
        if ("sz".equals(c)) return new String[]{"nro.e", "d"};
        if ("checklag".equals(c)) return new String[]{"nro.w", "F"};
        if ("ahs".equals(c)) return new String[]{"nro.F", "R"};
        if ("kvt".equals(c)) return new String[]{"nro.h", "j"};
        if ("nb".equals(c)) return new String[]{"nro.H", "T"};
        if ("cflag".equals(c)) return new String[]{"nro.V", "aq"};
        if ("ak".equals(c)) return new String[]{"nro.n", "x"};
        if ("ats".equals(c)) return new String[]{"nro.j", "n"};
        return null;
    }

    public static Boolean getModFlag(String cmd) {
        try {
            String[] target = resolveModFlagTarget(cmd);
            if (target == null) return null;
            Class<?> cls = getGameClass(target[0]);
            if (cls == null) return null;
            Field f = getTypedField(cls, target[1], boolean.class);
            if (f == null) return null;
            return f.getBoolean(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // Returns int[]{slot, remainingMinutes} for item 521 (Tự động luyện tập) in character's bag
    private static int[] findTdltItemInBag() {
        int slot = -1;
        int itemMins = 0;
        try {
            Class<?> clsCD = getGameClass("nro.cD");
            if (clsCD != null) {
                Method mFindSlot = getTypedMethod(clsCD, "b", true, int.class, short.class);
                if (mFindSlot != null) {
                    Object sObj = mFindSlot.invoke(null, (short) 521);
                    if (sObj instanceof Number) slot = ((Number) sObj).intValue();
                }
                Method mFindItem = getTypedMethod(clsCD, "a", true, clsCD, short.class);
                Object itemObj = (mFindItem != null) ? mFindItem.invoke(null, (short) 521) : null;
                if (itemObj != null) {
                    Field fOpts = getTypedFieldByTypeName(itemObj.getClass(), "b", "nro.cF[]");
                    Object rawOpts = (fOpts != null) ? fOpts.get(itemObj) : null;
                    if (rawOpts instanceof Object[]) {
                        Object[] opts = (Object[]) rawOpts;
                        boolean foundTimeOpt = false;
                        for (int i = 0; i < opts.length; i++) {
                            Object opt = opts[i];
                            if (opt == null) continue;
                            Field fOptTpl = getTypedFieldByTypeName(opt.getClass(), "a", "nro.cG");
                            Object optTpl = (fOptTpl != null) ? fOptTpl.get(opt) : null;
                            if (optTpl == null) continue;
                            Field fHq = getTypedField(optTpl.getClass(), "hQ", int.class);
                            if (fHq != null && fHq.getInt(optTpl) == 1) {
                                foundTimeOpt = true;
                                Field fBa = getTypedField(opt.getClass(), "bA", int.class);
                                if (fBa != null) itemMins = fBa.getInt(opt);
                                break;
                            }
                        }
                        if (!foundTimeOpt) {
                            itemMins = 60;
                        }
                    } else {
                        // Options not populated on bag item yet; treat as usable
                        itemMins = 60;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return new int[]{slot, itemMins};
    }

    private static String getAutoBuyTdltPrefString() {
        if (Boolean.TRUE.equals(autoBuyTdltPref)) return "on";
        if (Boolean.FALSE.equals(autoBuyTdltPref)) return "off";
        return "auto";
    }

    private static boolean isEffectiveAutoBuyTdlt() {
        if (autoBuyTdltPref != null) return autoBuyTdltPref.booleanValue();
        return "tdlt".equalsIgnoreCase(autoFarmMode);
    }

    private static int getActiveTdltMinutes() {
        try {
            Class<?> clsP = getGameClass("nro.p");
            if (clsP != null) {
                Method mB = getTypedMethod(clsP, "b", true, int.class);
                if (mB != null) {
                    Object res = mB.invoke(null);
                    if (res instanceof Number) return ((Number) res).intValue();
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static int getTotalGemsSafe() {
        try {
            Object myChar = getMyChar();
            Class<?> clsCd = getGameClass("nro.cd");
            if (myChar != null && clsCd != null) {
                Method mGems = getTypedMethod(clsCd, "F", false, int.class);
                if (mGems != null) {
                    Object gObj = mGems.invoke(myChar);
                    if (gObj instanceof Number) return ((Number) gObj).intValue();
                }
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private static int getBagFreeSlotsSafe() {
        try {
            Object myChar = getMyChar();
            if (myChar == null) return -1;
            Field fBag = getTypedFieldByTypeName(myChar.getClass(), "b", "nro.cD[]");
            Object rawBag = (fBag != null) ? fBag.get(myChar) : null;
            if (!(rawBag instanceof Object[])) return -1;
            Object[] bag = (Object[]) rawBag;
            int used = 0;
            for (int i = 0; i < bag.length; i++) {
                if (bag[i] != null) used++;
            }
            return Math.max(0, bag.length - used);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    // Safely travel to Map 5 (Đảo Kame), open Santa (NPC 39) shop by matching real menu label,
    // purchase TDLT item 521 (with gem/bag checks & confirmation), activate it, and return to farming map.
    public static synchronized boolean startBuyTdltWorker(final boolean manual) {
        if (buyingTdlt || cleaningBag || claimingFreeCharm) {
            lastTdltStatus = "Đang bận mua TDLT, nhận bùa hoặc dọn hành trang.";
            return false;
        }
        if (!isMidletLoaded() || getMyChar() == null) {
            lastTdltStatus = "Chưa vào trong game.";
            return false;
        }
        try {
            Class<?> clsF = getGameClass("nro.F");
            if (clsF != null) {
                Method mDead = getTypedMethod(clsF, "d", true, boolean.class);
                if (mDead != null && Boolean.TRUE.equals(mDead.invoke(null))) {
                    lastTdltStatus = "Nhân vật đang chết, tạm hoãn mua TDLT.";
                    return false;
                }
            }
        } catch (Throwable ignored) {}

        int activeMins = getActiveTdltMinutes();
        if (!manual && activeMins > 0) {
            return false;
        }

        int[] bagTdlt = findTdltItemInBag();
        if (!manual && bagTdlt[0] >= 0 && bagTdlt[1] > 0) {
            try {
                Class<?> clsX = getGameClass("nro.X");
                Method mUse = (clsX != null) ? getTypedMethod(clsX, "k", true, void.class, int.class) : null;
                if (mUse != null) {
                    mUse.invoke(null, Integer.valueOf(bagTdlt[0]));
                    farmFallbackActive = false;
                    Class<?> clsCt = getGameClass("nro.ct");
                    Field fCt = (clsCt != null) ? getTypedField(clsCt, "cT", boolean.class) : null;
                    if (fCt != null) fCt.setBoolean(null, true);
                    lastTdltStatus = "Đã kích hoạt TDLT từ hành trang (" + bagTdlt[1] + " phút).";
                    System.out.println("[BUY_TDLT] Activated existing item 521 from bag slot " + (bagTdlt[0] + 1) + " (" + bagTdlt[1] + " mins).");
                    return true;
                }
            } catch (Throwable ignored) {}
        }

        int bagFree = getBagFreeSlotsSafe();
        if (bagFree == 0 && bagTdlt[0] < 0) {
            lastTdltStatus = "Hành trang đã đầy, cần dọn đồ trước khi mua TDLT.";
            return false;
        }

        int totalGems = getTotalGemsSafe();
        if (totalGems <= 0) {
            lastTdltStatus = "Không đủ ngọc để mua TDLT (ngọc=" + totalGems + ").";
            return false;
        }

        long now = System.currentTimeMillis();
        if (!manual) {
            if (lastTdltBuyAttemptMs > 0L && (now - lastTdltBuyAttemptMs < 60000L)) {
                return false;
            }
            if (lastTdltBuyFailMs > 0L && (now - lastTdltBuyFailMs < 300000L)) {
                return false;
            }
        }

        final int qtySnapshot = Math.max(1, Math.min(20, tdltBuyQty));
        buyingTdlt = true;
        buyingTdltSinceMs = now;
        lastTdltBuyAttemptMs = now;
        lastTdltStatus = "Đang bay tới Map 5 (Đảo Kame) để mua TDLT...";

        Thread t = new Thread(new Runnable() {
            public void run() {
                int returnMap = -1;
                int returnZone = -1;
                try {
                    Class<?> clsAv = getGameClass("nro.av");
                    Class<?> clsAm = getGameClass("nro.am");
                    Class<?> clsCt = getGameClass("nro.ct");
                    Class<?> clsP = getGameClass("nro.p");
                    Field fH = (clsAv != null) ? getTypedField(clsAv, "h", int.class) : null;
                    Field fJ = (clsAv != null) ? getTypedField(clsAv, "j", int.class) : null;
                    int origMap = (fH != null) ? fH.getInt(null) : -1;
                    int origZone = (fJ != null) ? fJ.getInt(null) : -1;
                    returnMap = (autoFarmMap >= 0) ? autoFarmMap : origMap;
                    returnZone = (autoFarmZone >= 0) ? autoFarmZone : origZone;

                    // Disable mod's own unconfirmed Map 5 auto-buy flag so it never races with this worker
                    if (clsP != null) {
                        Field fB = getTypedField(clsP, "B", boolean.class);
                        if (fB != null) fB.setBoolean(null, false);
                    }

                    // Step 1: Travel to Map 5 (Đảo Kame) if not already there
                    int curMap = origMap;
                    if (curMap != 5) {
                        System.out.println("[BUY_TDLT] Traveling from map " + curMap + " -> Map 5 (Đảo Kame)...");
                        boolean started = travelToMap(5);
                        if (!started) {
                            lastTdltBuyFailMs = System.currentTimeMillis();
                            lastTdltStatus = "Chưa kích hoạt được Xmap tới Map 5.";
                            return;
                        }
                        long deadline = System.currentTimeMillis() + 35000L;
                        boolean retried = false;
                        while (running && System.currentTimeMillis() < deadline) {
                            Thread.sleep(600);
                            checkAndUnstickXmap();
                            curMap = (fH != null) ? fH.getInt(null) : -1;
                            if (curMap == 5) break;
                            Class<?> cls_f = getGameClass("nro.f");
                            Field fE = (cls_f != null) ? getTypedField(cls_f, "e", boolean.class) : null;
                            if (!retried && fE != null && !fE.getBoolean(null)) {
                                retried = true;
                                travelToMap(5);
                            }
                        }
                        if (curMap != 5) {
                            lastTdltBuyFailMs = System.currentTimeMillis();
                            lastTdltStatus = "Chưa tới được Map 5 sau 35s (đang ở map " + curMap + "), sẽ thử lại sau 5 phút.";
                            System.out.println("[BUY_TDLT] Failed to reach Map 5 (curMap=" + curMap + ").");
                            return;
                        }
                    }

                    Thread.sleep(700);
                    try { maybeAutoDismissUpdateDialog(); } catch (Throwable ignored) {}

                    // Step 2: Locate Santa NPC (templateId=39 or name contains "santa") and teleport next to him
                    int santaNpcId = -1;
                    int santaX = -1;
                    int npcCount = 0;
                    Object myChar = getMyChar();
                    if (clsCt != null && myChar != null) {
                        try {
                            Field fNpcs = getTypedFieldByTypeName(clsCt, "aa", "nro.cS");
                            Object rawNpcs = (fNpcs != null) ? fNpcs.get(null) : null;
                            if (rawNpcs instanceof Vector) {
                                Vector npcs = (Vector) rawNpcs;
                                npcCount = npcs.size();
                                for (int i = 0; i < npcs.size(); i++) {
                                    Object npc = npcs.elementAt(i);
                                    if (npc == null) continue;
                                    Field fTpl = getTypedFieldByTypeName(npc.getClass(), "a", "nro.cW");
                                    Object tpl = (fTpl != null) ? fTpl.get(npc) : null;
                                    if (tpl == null) continue;
                                    Field fTid = getTypedField(tpl.getClass(), "bA", int.class);
                                    int tid = (fTid != null) ? fTid.getInt(tpl) : -1;
                                    Field fName = getTypedField(tpl.getClass(), "g", String.class);
                                    if (fName == null) fName = getTypedField(tpl.getClass(), "b", String.class);
                                    String nm = (fName != null && fName.get(tpl) != null) ? String.valueOf(fName.get(tpl)) : "";
                                    if (tid == 39 || nm.toLowerCase(Locale.ROOT).contains("santa")) {
                                        santaNpcId = tid;
                                        Field fNx = getTypedField(npc.getClass(), "gv", int.class);
                                        if (fNx != null) santaX = fNx.getInt(npc);
                                        break;
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (santaNpcId < 0) santaNpcId = 39;

                    if (santaX > 0 && myChar != null) {
                        try {
                            Field fCy = getTypedField(myChar.getClass(), "gA", int.class);
                            int cy = (fCy != null) ? fCy.getInt(myChar) : 0;
                            Class<?> clsF = getGameClass("nro.F");
                            Method mTp = (clsF != null) ? getTypedMethod(clsF, "a", true, void.class, int.class, int.class) : null;
                            if (mTp != null) {
                                mTp.invoke(null, Integer.valueOf(santaX), Integer.valueOf(cy));
                                Thread.sleep(450);
                            }
                        } catch (Throwable ignored) {}
                    }

                    // Step 3: Open Santa menu (cmd 33), detect exact "Cửa hàng" menu index, confirm (cmd 32)
                    Method mAmInst = (clsAm != null) ? getTypedMethodByReturnName(clsAm, "a", true, "nro.am") : null;
                    Object amInst = (mAmInst != null) ? mAmInst.invoke(null) : null;
                    if (amInst == null) {
                        lastTdltBuyFailMs = System.currentTimeMillis();
                        lastTdltStatus = "Không tìm thấy nro.am để giao dịch với Santa.";
                        return;
                    }

                    int shopMenuIdx = 0;
                    String menuDiag = "";
                    try {
                        Method mOpenNpc = getTypedMethod(clsAm, "Q", false, void.class, int.class);
                        if (mOpenNpc != null) {
                            mOpenNpc.invoke(amInst, Integer.valueOf(santaNpcId));
                            Thread.sleep(900);
                        }
                    } catch (Throwable ignored) {}
                    try {
                        Class<?> clsCr = getGameClass("nro.cr");
                        Field fMenu = (clsCr != null) ? getTypedFieldByTypeName(clsCr, "a", "nro.cL") : null;
                        Object menuObj = (fMenu != null) ? fMenu.get(null) : null;
                        if (menuObj != null) {
                            Field fVec = getTypedFieldByTypeName(menuObj.getClass(), "t", "nro.cS");
                            Object rawVec = (fVec != null) ? fVec.get(menuObj) : null;
                            if (rawVec instanceof Vector) {
                                Vector mv = (Vector) rawVec;
                                StringBuilder msb = new StringBuilder();
                                int foundIdx = -1;
                                for (int mi = 0; mi < mv.size(); mi++) {
                                    Object cmdObj = mv.elementAt(mi);
                                    if (cmdObj == null) continue;
                                    String lbl = "";
                                    Field fLbl = getTypedField(cmdObj.getClass(), "a", String.class);
                                    if (fLbl != null && fLbl.get(cmdObj) != null) {
                                        lbl = String.valueOf(fLbl.get(cmdObj));
                                    } else {
                                        Field fLbl2 = getTypedField(cmdObj.getClass(), "J", String.class);
                                        if (fLbl2 != null && fLbl2.get(cmdObj) != null) lbl = String.valueOf(fLbl2.get(cmdObj));
                                    }
                                    if (msb.length() > 0) msb.append("|");
                                    msb.append(mi).append(":").append(lbl.replace('\n', ' ').trim());
                                    String lowLbl = lbl.toLowerCase(Locale.ROOT);
                                    if (foundIdx < 0 && (lowLbl.contains("cửa hàng") || lowLbl.contains("cua hang") || lowLbl.contains("mua bán") || lowLbl.contains("shop"))) {
                                        foundIdx = mi;
                                    }
                                }
                                menuDiag = msb.toString();
                                if (foundIdx >= 0) shopMenuIdx = foundIdx;
                            }
                        }
                    } catch (Throwable ignored) {}
                    try {
                        Method mConfirmMenu = getTypedMethod(clsAm, "a", false, void.class, short.class, byte.class);
                        if (mConfirmMenu != null) {
                            mConfirmMenu.invoke(amInst, Short.valueOf((short) santaNpcId), Byte.valueOf((byte) shopMenuIdx));
                            Thread.sleep(1000);
                        }
                    } catch (Throwable ignored) {}

                    // Step 4: Purchase item 521 (buyItem(byte type=1, int id=521, int qty=0)) and confirm result
                    int beforeGems = getTotalGemsSafe();
                    int[] beforeTdlt = findTdltItemInBag();
                    int beforeMins = Math.max(0, beforeTdlt[1]);
                    int beforeBuff = Math.max(0, getActiveTdltMinutes());
                    if (beforeGems <= 0) {
                        lastTdltBuyFailMs = System.currentTimeMillis();
                        lastTdltStatus = "Hết ngọc khi tới Santa (ngọc=" + beforeGems + ").";
                        return;
                    }
                    int buyCount = Math.max(1, Math.min(qtySnapshot, beforeGems));
                    Method mBuy = getTypedMethod(clsAm, "a", false, void.class, byte.class, int.class, int.class);
                    if (mBuy == null) {
                        lastTdltBuyFailMs = System.currentTimeMillis();
                        lastTdltStatus = "Không tìm thấy hàm mua đồ Santa (nro.am.a(byte,int,int)).";
                        return;
                    }
                    for (int bi = 0; bi < buyCount && running; bi++) {
                        mBuy.invoke(amInst, Byte.valueOf((byte) 1), Integer.valueOf(521), Integer.valueOf(0));
                        Thread.sleep(450);
                    }

                    boolean confirmed = false;
                    int[] afterTdlt = beforeTdlt;
                    int afterGems = beforeGems;
                    int afterBuff = beforeBuff;
                    long waitEnd = System.currentTimeMillis() + 3000L;
                    while (running && System.currentTimeMillis() < waitEnd) {
                        Thread.sleep(300);
                        afterTdlt = findTdltItemInBag();
                        afterGems = getTotalGemsSafe();
                        afterBuff = Math.max(0, getActiveTdltMinutes());
                        if (afterTdlt[1] > beforeMins || afterGems < beforeGems || afterBuff > beforeBuff) {
                            confirmed = true;
                            break;
                        }
                    }

                    // Close Santa menu cleanly
                    try {
                        Class<?> clsCL = getGameClass("nro.cL");
                        Method mHx = (clsCL != null) ? getTypedMethod(clsCL, "hX", true, void.class) : null;
                        if (mHx != null) mHx.invoke(null);
                    } catch (Throwable ignored) {}
                    try { dismissDialog(); } catch (Throwable ignored) {}

                    if (confirmed) {
                        lastTdltBuyFailMs = 0L;
                        farmFallbackActive = false;
                        // Activate bought item 521 right away if no TDLT buff is currently active
                        if (afterTdlt[0] >= 0 && afterTdlt[1] > 0 && afterBuff <= 0) {
                            try {
                                Class<?> clsX = getGameClass("nro.X");
                                Method mUse = (clsX != null) ? getTypedMethod(clsX, "k", true, void.class, int.class) : null;
                                if (mUse != null) {
                                    mUse.invoke(null, Integer.valueOf(afterTdlt[0]));
                                    Thread.sleep(350);
                                    afterBuff = Math.max(0, getActiveTdltMinutes());
                                }
                            } catch (Throwable ignored) {}
                        }
                        if (clsCt != null && afterBuff > 0 && ("tdlt".equalsIgnoreCase(autoFarmMode) || Boolean.TRUE.equals(autoBuyTdltPref))) {
                            Field fCt = getTypedField(clsCt, "cT", boolean.class);
                            if (fCt != null) fCt.setBoolean(null, true);
                        }
                        lastTdltStatus = "Đã mua TDLT tại Santa (yêu cầu " + buyCount + ", ngọc " + beforeGems + " -> " + afterGems +
                                         ", buff=" + afterBuff + "p, túi=" + Math.max(0, afterTdlt[1]) + "p).";
                        System.out.println("[BUY_TDLT] " + lastTdltStatus);
                    } else {
                        lastTdltBuyFailMs = System.currentTimeMillis();
                        lastTdltStatus = "Chưa mua được TDLT tại Santa (thử lại sau 5 phút). [npc=" + santaNpcId + "/" + npcCount +
                                         ",menu=" + shopMenuIdx + ":" + menuDiag + ",gems=" + beforeGems + "->" + afterGems + "]";
                        System.out.println("[BUY_TDLT] " + lastTdltStatus);
                    }
                } catch (Throwable ex) {
                    lastTdltBuyFailMs = System.currentTimeMillis();
                    lastTdltStatus = "Lỗi mua TDLT: " + ex.getMessage();
                    System.out.println("[BUY_TDLT] error: " + ex);
                } finally {
                    // Step 5: Always return to the configured farming map & zone
                    try {
                        Class<?> clsAv = getGameClass("nro.av");
                        Field fH = (clsAv != null) ? getTypedField(clsAv, "h", int.class) : null;
                        int nowMap = (fH != null) ? fH.getInt(null) : -1;
                        if (returnMap >= 0 && nowMap != returnMap && running) {
                            System.out.println("[BUY_TDLT] Returning from map " + nowMap + " -> map " + returnMap + "...");
                            if (travelToMap(returnMap)) {
                                long retDeadline = System.currentTimeMillis() + 35000L;
                                while (running && System.currentTimeMillis() < retDeadline) {
                                    Thread.sleep(600);
                                    checkAndUnstickXmap();
                                    int nm = (fH != null) ? fH.getInt(null) : -1;
                                    if (nm == returnMap) break;
                                }
                            }
                        }
                        if (autoFarmActive) {
                            if (returnZone >= 0) {
                                Class<?> clsAv2 = getGameClass("nro.av");
                                Field fJ2 = (clsAv2 != null) ? getTypedField(clsAv2, "j", int.class) : null;
                                int nz = (fJ2 != null) ? fJ2.getInt(null) : -1;
                                if (nz != returnZone) {
                                    executeModAction("k" + returnZone);
                                    Thread.sleep(600);
                                }
                            }
                            applyFarmModeFlags(autoFarmMode);
                        }
                    } catch (Throwable ignored) {}
                    buyingTdlt = false;
                    buyingTdltSinceMs = 0L;
                    lastWatchdogTravelMs = 0L;
                }
            }
        }, "NRO-BuyTdlt-Worker");
        t.setDaemon(true);
        buyTdltThread = t;
        t.start();
        return true;
    }

    // Set or clear in-game TDLT flag (nro.ct.cT), use TDLT item 521 from bag, or trigger safe auto-buy at Map 5 (Đảo Kame)
    private static void syncInGameTdltState(boolean enable) {
        try {
            Class<?> clsCt = getGameClass("nro.ct");
            Class<?> clsP = getGameClass("nro.p");
            Class<?> clsF = getGameClass("nro.F");
            Class<?> clsA = getGameClass("nro.A");

            if (!enable) {
                if (clsP != null) {
                    Field fZ = getTypedField(clsP, "z", boolean.class);
                    if (fZ != null) fZ.setBoolean(null, false);
                    Field fB = getTypedField(clsP, "B", boolean.class);
                    if (fB != null) fB.setBoolean(null, false);
                }
                if (clsCt != null) {
                    Field fCt = getTypedField(clsCt, "cT", boolean.class);
                    if (fCt != null) fCt.setBoolean(null, false);
                }
                return;
            }

            // enable == true: Ensure mod controller is initialized, keep nro.p.z = true, nro.ct.cT = true, and Goback enabled
            ensureModControllerInitialized();
            ensureAutoSkillConfigured();
            if (clsP != null) {
                Field fZ = getTypedField(clsP, "z", boolean.class);
                if (fZ != null) fZ.setBoolean(null, true);
                Field fB = getTypedField(clsP, "B", boolean.class);
                if (fB != null) fB.setBoolean(null, false);
            }
            if (clsCt != null) {
                Field fCt = getTypedField(clsCt, "cT", boolean.class);
                if (fCt != null) fCt.setBoolean(null, true);
            }
            if (clsA != null) {
                Field fJ = getTypedField(clsA, "J", boolean.class);
                if (fJ != null) fJ.setBoolean(null, true);
                updateGobackTarget(autoFarmMap, autoFarmZone);
            }

            // Ensure nro.F.aL >= 1 (auto-renew threshold) and nro.F.aQ >= 1 (Santa purchase quantity)
            if (clsF != null) {
                Field fAl = getTypedField(clsF, "aL", int.class);
                if (fAl != null && fAl.getInt(null) < 1) {
                    fAl.setInt(null, 1);
                }
                Field fAq = getTypedField(clsF, "aQ", int.class);
                if (fAq != null && fAq.getInt(null) < 1) {
                    fAq.setInt(null, 1);
                }
            }

            // Check if TDLT buff icon is active via nro.p.b()
            int tdltMinutes = -1;
            if (clsP != null) {
                try {
                    Method mB = getTypedMethod(clsP, "b", true, int.class);
                    if (mB != null) {
                        Object res = mB.invoke(null);
                        if (res instanceof Number) tdltMinutes = ((Number) res).intValue();
                    }
                } catch (Throwable ignored) {}
            }

            // Case 1: Active TDLT buff already running (tdltMinutes > 0)
            if (tdltMinutes > 0) {
                farmFallbackActive = false;
                if (clsCt != null) {
                    Field fCt = getTypedField(clsCt, "cT", boolean.class);
                    if (fCt != null) fCt.setBoolean(null, true);
                }
                long nowLog = System.currentTimeMillis();
                if (nowLog - lastTdltLogMs >= 60000L) {
                    lastTdltLogMs = nowLog;
                    System.out.println("[BRIDGE] TDLT active with " + tdltMinutes + " minutes remaining.");
                }
                return;
            }

            // Case 2: Check bag for item 521 with > 0 minutes
            int[] bagTdlt = findTdltItemInBag();
            int slot = bagTdlt[0];
            int itemMins = bagTdlt[1];

            if (slot != -1 && itemMins > 0) {
                farmFallbackActive = false;
                try {
                    Class<?> clsX = getGameClass("nro.X");
                    if (clsX != null) {
                        Method mUse = getTypedMethod(clsX, "k", true, void.class, int.class);
                        if (mUse != null) {
                            mUse.invoke(null, slot);
                            System.out.println("[BRIDGE] Activated TDLT item 521 from bag slot " + slot + " (" + itemMins + " mins)");
                        }
                    }
                } catch (Throwable ignored) {}
                if (clsCt != null) {
                    Field fCt = getTypedField(clsCt, "cT", boolean.class);
                    if (fCt != null) fCt.setBoolean(null, true);
                }
                return;
            }

            // Case 3: No usable item 521 in bag -> automatically fall back to pure farm (up chay):
            // turn off expired in-game TDLT (cT=false) so it never stalls, and keep Tàn Sát + Tự nhặt + Goback active!
            farmFallbackActive = true;
            if (clsCt != null) {
                Field fCt = getTypedField(clsCt, "cT", boolean.class);
                if (fCt != null) fCt.setBoolean(null, false);
            }

            Object myChar = getMyChar();
            Class<?> clsCd = getGameClass("nro.cd");
            int totalGems = 0;
            if (myChar != null && clsCd != null) {
                try {
                    Method mGems = getTypedMethod(clsCd, "F", false, int.class);
                    if (mGems != null) {
                        Object gObj = mGems.invoke(myChar);
                        if (gObj instanceof Number) totalGems = ((Number) gObj).intValue();
                    }
                } catch (Throwable ignored) {}
            }

            // If auto-buy TDLT is enabled, delegate Map 5 Santa purchase to our safe BuyTdlt-Worker
            // (with real menu detection, confirmation, and return to farming map).
            if (isEffectiveAutoBuyTdlt() && startBuyTdltWorker(false)) {
                return;
            }

            long now = System.currentTimeMillis();
            if (now - lastTdltLogMs >= 60000L) {
                lastTdltLogMs = now;
                System.out.println("[BRIDGE] Out of TDLT (slot=" + slot + ", mins=" + itemMins + "); running pure farm (up chay: ts=true, anhat=true, cT=false).");
            }
        } catch (Throwable t) {
            System.out.println("[BRIDGE] syncInGameTdltState error: " + t);
        }
    }

    // Idempotently set a mod boolean feature to desired state without accidental toggle-off
    public static boolean setModFlag(String cmd, boolean desired) {
        try {
            ensureModControllerInitialized();
            String c = cmd.trim().toLowerCase(Locale.ROOT);
            // Special dependency: tdlt requires gb (nro.A.J == true) and target map locked before enabling
            if ("tdlt".equals(c) && desired) {
                setModFlag("gb", true);
                updateGobackTarget(autoFarmMap, autoFarmZone);
            }
            // Special dependency: ts/ats requires a valid auto-skill in nro.j.a before enabling
            if (("ts".equals(c) || "ats".equals(c)) && desired) {
                ensureAutoSkillConfigured();
            }

            // Set directly on the typed boolean static field
            String[] target = resolveModFlagTarget(c);
            if (target == null) return false;
            Class<?> cls = getGameClass(target[0]);
            if (cls == null) return false;
            Field f = getTypedField(cls, target[1], boolean.class);
            if (f == null) return false;
            if (f.getBoolean(null) != desired) {
                f.setBoolean(null, desired);
            }

            // If enabling gb, always lock in the goback map & zone
            if ("gb".equals(c) && desired) {
                updateGobackTarget(autoFarmMap, autoFarmZone);
            }
            // Sync in-game TDLT state (nro.ct.cT) when toggling tdlt
            if ("tdlt".equals(c)) {
                syncInGameTdltState(desired);
            }
            return true;
        } catch (Throwable t) {
            System.out.println("[BRIDGE] setModFlag error for [" + cmd + "]: " + t);
            return false;
        }
    }

    public static void updateGobackTarget(int prefMap, int prefZone) {
        try {
            Class<?> clsA = getGameClass("nro.A");
            Class<?> clsAv = getGameClass("nro.av");
            if (clsA == null) return;

            int mapToSave = prefMap;
            if (mapToSave < 0 && clsAv != null) {
                Field fH = getTypedField(clsAv, "h", int.class);
                if (fH != null) mapToSave = fH.getInt(null);
            }
            int zoneToSave = prefZone;
            if (zoneToSave < 0 && clsAv != null) {
                Field fJ = getTypedField(clsAv, "j", int.class);
                if (fJ != null) zoneToSave = fJ.getInt(null);
            }
            Field fAj = getTypedField(clsA, "aj", int.class);
            if (fAj != null && mapToSave >= 0) {
                fAj.setInt(null, mapToSave);
            }
            Field fAl = getTypedField(clsA, "al", int.class);
            if (fAl != null && zoneToSave >= 0) {
                fAl.setInt(null, zoneToSave);
            }
        } catch (Throwable t) {
            System.out.println("[BRIDGE] updateGobackTarget error: " + t);
        }
    }

    // Pause conflicting combat/TDLT/goback loops so Xmap can walk/teleport through portals unobstructed
    public static void pauseAutoForTravel(int targetMapId) {
        try {
            // 0. Dismiss any open NPC/confirm dialog that could block movement
            Class<?> clsQ = getGameClass("nro.Q");
            if (clsQ != null) {
                Method mBo = getTypedMethod(clsQ, "bo", true, void.class);
                if (mBo != null) mBo.invoke(null);
            }
            // 1. Pause Tàn Sát (nro.j.n = false)
            Class<?> clsJ = getGameClass("nro.j");
            if (clsJ != null) {
                Field fN = getTypedField(clsJ, "n", boolean.class);
                if (fN != null) fN.setBoolean(null, false);
            }
            // 2. Pause Mod TDLT (nro.p.z = false, nro.p.B = false) so nro.p.ad() doesn't re-enable cT or hijack Xmap to Map 5
            Class<?> clsP = getGameClass("nro.p");
            if (clsP != null) {
                Field fZ = getTypedField(clsP, "z", boolean.class);
                if (fZ != null) fZ.setBoolean(null, false);
                Field fB = getTypedField(clsP, "B", boolean.class);
                if (fB != null) fB.setBoolean(null, false);
            }
            // 3. Pause Goback during transit (nro.A.J = false, nro.A.I = false) and pre-set new target map (nro.A.aj)
            Class<?> clsA = getGameClass("nro.A");
            if (clsA != null) {
                Field fJ = getTypedField(clsA, "J", boolean.class);
                if (fJ != null) fJ.setBoolean(null, false);
                Field fI = getTypedField(clsA, "I", boolean.class);
                if (fI != null) fI.setBoolean(null, false);
                if (targetMapId >= 0) {
                    Field fAj = getTypedField(clsA, "aj", int.class);
                    if (fAj != null) fAj.setInt(null, targetMapId);
                }
            }
            // 4. Turn off Khóa Vị Trí (nro.h.j = false) so nro.h.w() doesn't teleport char back to old X/Y on starting map
            Class<?> clsH = getGameClass("nro.h");
            if (clsH != null) {
                Field fKvt = getTypedField(clsH, "j", boolean.class);
                if (fKvt != null) fKvt.setBoolean(null, false);
            }
            // 5. Turn off in-game TDLT (nro.ct.cT = false, nro.ct.a().iT = 0) so GameScr stops pulling char to mobs
            Class<?> clsCt = getGameClass("nro.ct");
            if (clsCt != null) {
                Field fCt = getTypedField(clsCt, "cT", boolean.class);
                if (fCt != null) fCt.setBoolean(null, false);
                try {
                    Method mInstCt = getTypedMethodByReturnName(clsCt, "a", true, "nro.ct");
                    Object instCt = (mInstCt != null) ? mInstCt.invoke(null) : null;
                    if (instCt != null) {
                        Field fIt = getTypedField(clsCt, "iT", int.class);
                        if (fIt != null) fIt.setInt(instCt, 0);
                    }
                } catch (Throwable ignored) {}
            }
            // 6. Clear active character auto-move target (nro.cQ a) and mob focus (nro.cN e)
            Class<?> clsCd = getGameClass("nro.cd");
            Object myChar = getMyChar();
            if (clsCd != null && myChar != null) {
                Field fMove = getTypedFieldByTypeName(clsCd, "a", "nro.cQ");
                if (fMove != null) fMove.set(myChar, null);
                Field fMob = getTypedFieldByTypeName(clsCd, "e", "nro.cN");
                if (fMob != null) fMob.set(myChar, null);
            }
        } catch (Throwable t) {
            System.out.println("[BRIDGE] pauseAutoForTravel error: " + t);
        }
    }

    // Prevent Xmap from deadlocking if Capsule menu (nro.cr.b.g) fails to open within 1.8 seconds
    public static void checkAndUnstickXmap() {
        try {
            Class<?> cls_f = getGameClass("nro.f");
            if (cls_f == null) return;
            Field fE = getTypedField(cls_f, "e", boolean.class);
            Field fH = getTypedField(cls_f, "h", boolean.class);
            Field fG = getTypedField(cls_f, "g", boolean.class);
            Field fB = getTypedField(cls_f, "b", long.class);
            if (fE != null && fE.getBoolean(null) && fH != null && fH.getBoolean(null) && fG != null && !fG.getBoolean(null)) {
                long capStart = (fB != null) ? fB.getLong(null) : 0L;
                if (capStart > 0L && System.currentTimeMillis() - capStart > 1800L) {
                    fG.setBoolean(null, true);
                    System.out.println("[BRIDGE] Unstuck Xmap capsule wait (falling back to portal travel)");
                }
            }
        } catch (Throwable ignored) {}
    }

    // Call Xmap travel to mapId
    public static boolean travelToMap(int mapId) {
        lastXmapError = "";
        try {
            if (!isMidletLoaded()) {
                lastXmapError = "Game chưa khởi chạy.";
                return false;
            }
            Object myChar = getMyChar();
            int curMap = -1;
            Class<?> clsAv = getGameClass("nro.av");
            if (clsAv != null) {
                Field fH = getTypedField(clsAv, "h", int.class);
                if (fH != null) curMap = fH.getInt(null);
            }
            if (myChar == null || curMap < 0) {
                lastXmapError = "Chưa vào trong game để dùng Xmap.";
                System.out.println("[BRIDGE] travelToMap(" + mapId + ") aborted: not in game (myChar=" + (myChar != null) + ", curMap=" + curMap + ")");
                return false;
            }

            ensureModControllerInitialized();
            Class<?> clsF = getGameClass("nro.F");
            if (clsF != null) {
                Method mDead = getTypedMethod(clsF, "d", true, boolean.class);
                if (mDead != null && Boolean.TRUE.equals(mDead.invoke(null))) {
                    lastXmapError = "Nhân vật đang chết, hãy hồi sinh trước khi dùng Xmap.";
                    System.out.println("[BRIDGE] travelToMap(" + mapId + ") aborted: character is dead");
                    return false;
                }
                // Keep Xmap step interval >= 1000ms (lowering to 350ms deadlocks popup countdown mode F.y==0 at low FPS)
                Field fStepDelay = getTypedField(clsF, "J", long.class);
                if (fStepDelay != null && fStepDelay.getLong(null) < 1000L) {
                    fStepDelay.setLong(null, 1000L);
                }
                // Use direct waypoint teleport mode (nro.F.y = 1 -> nro.K.a(wp)) instead of popup countdown (0),
                // which stalls on headless/low-FPS MicroEmulator when nro.ad.dn resets before reaching 0.
                Field fMoveMode = getTypedField(clsF, "y", byte.class);
                if (fMoveMode != null && fMoveMode.getByte(null) == 0) {
                    fMoveMode.setByte(null, (byte) 1);
                }
            }

            if (curMap == mapId) {
                stopXmap();
                System.out.println("[BRIDGE] travelToMap(" + mapId + "): already at target map " + curMap);
                return true;
            }

            pauseAutoForTravel(mapId);

            Class<?> cls_f = getGameClass("nro.f");
            if (cls_f == null) {
                lastXmapError = "Không tìm thấy mô-đun Xmap (nro.f) trong game.";
                return false;
            }

            // Reset any stale Xmap capsule/delay flags before starting new route (keep e=false before b(mapId))
            Field fE = getTypedField(cls_f, "e", boolean.class);
            Field fL = getTypedField(cls_f, "l", int.class);
            Field fG = getTypedField(cls_f, "g", boolean.class);
            Field fH = getTypedField(cls_f, "h", boolean.class);
            Field fC = getTypedField(cls_f, "c", long.class);
            Field fB = getTypedField(cls_f, "b", long.class);
            if (fE != null) fE.setBoolean(null, false);
            if (fL != null) fL.setInt(null, mapId);
            if (fG != null) fG.setBoolean(null, false);
            if (fH != null) fH.setBoolean(null, false);
            if (fC != null) fC.setLong(null, 0L);
            if (fB != null) fB.setLong(null, 0L);

            // Call nro.f.b(mapId) to set target map and start Xmap
            Method bMeth = getTypedMethod(cls_f, "b", true, void.class, int.class);
            if (bMeth != null) {
                bMeth.invoke(null, mapId);
            } else if (fE == null || fL == null) {
                lastXmapError = "Không tìm thấy hàm khởi chạy Xmap (nro.f.b).";
                return false;
            }

            // Ensure target map and running flag are active
            if (fL != null) fL.setInt(null, mapId);
            if (fE != null) fE.setBoolean(null, true);

            // Log route preview if BFS method nro.f.a(int) is available (note: home-map edges may be added on first tick)
            String routeInfo = "pending-first-tick";
            try {
                Method mFindPath = getTypedMethod(cls_f, "a", true, int[].class, int.class);
                if (mFindPath != null) {
                    int[] path = (int[]) mFindPath.invoke(null, mapId);
                    routeInfo = (path != null) ? (path.length + " steps") : "null (will resolve on tick)";
                }
            } catch (Throwable ignored) {}

            // Trigger an immediate step tick if GameScr loop is active
            boolean runningFlag = (fE != null) && fE.getBoolean(null);
            if (!runningFlag) {
                lastXmapError = "Không thể kích hoạt trạng thái chạy Xmap.";
                return false;
            }
            System.out.println("[BRIDGE] Travel to map " + mapId + " triggered from map " + curMap + " via nro.f.b(" + mapId + ") [route=" + routeInfo + "]");
            return true;
        } catch (Throwable t) {
            lastXmapError = "Lỗi kích hoạt Xmap: " + t.getMessage();
            System.out.println("[BRIDGE] travelToMap error: " + t);
        }
        return false;
    }

    // Stop Xmap
    public static boolean stopXmap() {
        try {
            Class<?> cls_f = getGameClass("nro.f");
            if (cls_f != null) {
                Field fE = getTypedField(cls_f, "e", boolean.class);
                if (fE != null) fE.setBoolean(null, false);
                Field fG = getTypedField(cls_f, "g", boolean.class);
                if (fG != null) fG.setBoolean(null, false);
                Field fH = getTypedField(cls_f, "h", boolean.class);
                if (fH != null) fH.setBoolean(null, false);
                Field fC = getTypedField(cls_f, "c", long.class);
                if (fC != null) fC.setLong(null, 0L);
                Object myChar = getMyChar();
                Class<?> clsCd = getGameClass("nro.cd");
                if (clsCd != null && myChar != null) {
                    Field fMove = getTypedFieldByTypeName(clsCd, "a", "nro.cQ");
                    if (fMove != null) fMove.set(myChar, null);
                }
                System.out.println("[BRIDGE] Stop Xmap triggered");
                return true;
            }
        } catch (Throwable t) {
            System.out.println("[BRIDGE] stopXmap error: " + t);
        }
        return false;
    }

    // Apply selected server index (1-based) to nro.ak AND sync active host/port/language/label (mirrors nro.ak.co())
    private static boolean applySelectedServer(int serverNum, boolean persistRms, boolean connectNow) {
        try {
            Class<?> clsAk = getGameClass("nro.ak");
            Class<?> clsHero = getGameClass("nro.hero68");
            Class<?> clsAl = getGameClass("nro.aL");
            Class<?> clsCJ = getGameClass("nro.cJ");
            Class<?> clsAg = getGameClass("nro.ag");
            Class<?> clsCr = getGameClass("nro.cr");
            if (clsAk == null || clsHero == null) {
                lastLoginError = "Không tìm thấy lớp cấu hình máy chủ (nro.ak/nro.hero68).";
                return false;
            }

            int svIdx = serverNum - 1;
            Field fHosts = getTypedField(clsAk, "n", String[].class);
            Field fPorts = getTypedField(clsAk, "d", short[].class);
            Field fNames = getTypedField(clsAk, "m", String[].class);
            Field fLangs = getTypedField(clsAk, "f", byte[].class);
            String[] hosts = (fHosts != null) ? (String[]) fHosts.get(null) : null;
            short[] ports = (fPorts != null) ? (short[]) fPorts.get(null) : null;
            String[] names = (fNames != null) ? (String[]) fNames.get(null) : null;
            byte[] langs = (fLangs != null) ? (byte[]) fLangs.get(null) : null;

            if (hosts == null || ports == null || hosts.length == 0 || ports.length == 0) {
                lastLoginError = "Danh sách máy chủ trong game chưa được khởi tạo.";
                System.out.println("[BRIDGE] applySelectedServer(" + serverNum + ") failed: server arrays not ready");
                return false;
            }
            if (svIdx < 0 || svIdx >= hosts.length || svIdx >= ports.length) {
                lastLoginError = "Máy chủ #" + serverNum + " nằm ngoài danh sách game (1-" + Math.min(hosts.length, ports.length) + ").";
                System.out.println("[BRIDGE] applySelectedServer(" + serverNum + ") out of bounds (hosts=" + hosts.length + ", ports=" + ports.length + ")");
                return false;
            }

            String targetHost = hosts[svIdx];
            int targetPort = ports[svIdx] & 0xFFFF;
            String targetName = (names != null && svIdx < names.length && names[svIdx] != null) ? names[svIdx] : ("Server " + serverNum);
            byte targetLang = (langs != null && svIdx < langs.length) ? langs[svIdx] : (byte) 0;

            if (targetHost == null || targetHost.trim().isEmpty() || targetPort <= 0) {
                lastLoginError = "Cấu hình máy chủ #" + serverNum + " không hợp lệ (" + targetHost + ":" + targetPort + ").";
                return false;
            }

            // 1. Set selected server index in nro.ak.dn and persist to RMS svselect
            Field fDn = getTypedField(clsAk, "dn", int.class);
            if (fDn != null) fDn.setInt(null, svIdx);
            if (persistRms && clsAg != null) {
                String svKey = "svselect";
                Field fAa = getTypedField(clsAk, "aa", String.class);
                if (fAa != null) {
                    Object keyObj = fAa.get(null);
                    if (keyObj instanceof String && !((String) keyObj).isEmpty()) {
                        svKey = (String) keyObj;
                    }
                }
                Method saveInt = getTypedMethod(clsAg, "a", true, void.class, String.class, int.class);
                if (saveInt != null) saveInt.invoke(null, svKey, svIdx);
            }

            // 2. Sync active server host/port/language/label (exact fields updated by nro.ak.co())
            Field fQ = getTypedField(clsHero, "Q", String.class);
            Field fBc = getTypedField(clsHero, "bC", int.class);
            if (fQ != null) fQ.set(null, targetHost);
            if (fBc != null) fBc.setInt(null, targetPort);

            if (clsAl != null) {
                Field fZ = getTypedField(clsAl, "Z", byte.class);
                byte curLang = (fZ != null) ? fZ.getByte(null) : (byte) -1;
                if (curLang != targetLang) {
                    Method mSetLang = getTypedMethod(clsAl, "a", true, void.class, byte.class);
                    if (mSetLang != null) mSetLang.invoke(null, targetLang);
                }
            }
            if (clsCJ != null) {
                Field fAg = getTypedField(clsCJ, "ag", String.class);
                if (fAg != null) fAg.set(null, targetName);
            }

            // 3. Open TCP connection to the newly selected host:port if requested
            if (connectNow && clsCr != null) {
                Method mCr = getTypedMethod(clsCr, "cR", true, void.class);
                if (mCr != null) mCr.invoke(null);
            }

            System.out.println("[BRIDGE] Selected server #" + serverNum + " (idx=" + svIdx + "): " + targetName + " -> " + targetHost + ":" + targetPort + " (lang=" + targetLang + ")");
            return true;
        } catch (Throwable t) {
            lastLoginError = "Lỗi chuyển máy chủ: " + t.getMessage();
            System.out.println("[BRIDGE] applySelectedServer(" + serverNum + ") error: " + t);
            return false;
        }
    }

    private static void resetSessionConnectBackoff() {
        try {
            Class<?> clsAn = getGameClass("nro.an");
            if (clsAn == null) return;
            Method mB = getTypedMethodByReturnName(clsAn, "b", true, "nro.an");
            Object sess = (mB != null) ? mB.invoke(null) : null;
            if (sess != null) {
                Field fAe = getTypedField(clsAn, "ae", long.class);
                if (fAe != null) fAe.setLong(sess, 0L);
            }
        } catch (Throwable ignored) {}
    }

    private static boolean isSessionConnected() {
        try {
            Class<?> clsAn = getGameClass("nro.an");
            if (clsAn == null) return false;
            Method mB = getTypedMethodByReturnName(clsAn, "b", true, "nro.an");
            Object sess = (mB != null) ? mB.invoke(null) : null;
            if (sess != null) {
                Method mI = getTypedMethod(clsAn, "i", false, boolean.class);
                if (mI != null) return Boolean.TRUE.equals(mI.invoke(sess));
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // Account name last saved by the game itself (updated by in-game logins as well as directLogin).
    private static String readSavedRmsAccount() {
        try {
            Class<?> clsAg = getGameClass("nro.ag");
            Method mLoadStr = (clsAg != null) ? getTypedMethod(clsAg, "d", true, String.class, String.class) : null;
            Object accObj = (mLoadStr != null) ? mLoadStr.invoke(null, "acc") : null;
            return (accObj != null) ? String.valueOf(accObj).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    // Log watchdog failures without flooding: the same error is printed at most once per minute.
    private static void logWatchdogError(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        StackTraceElement[] trace = cause.getStackTrace();
        String msg = cause + ((trace != null && trace.length > 0) ? " at " + trace[0] : "");
        for (int i = 0; trace != null && i < trace.length; i++) {
            if ("runWatchdogLoop".equals(trace[i].getMethodName())) {
                msg += " (watchdog line " + trace[i].getLineNumber() + ")";
                break;
            }
        }
        long now = System.currentTimeMillis();
        if (msg.equals(lastWatchdogErrorMsg) && now - lastWatchdogErrorMs < 60000L) return;
        lastWatchdogErrorMsg = msg;
        lastWatchdogErrorMs = now;
        System.out.println("[WATCHDOG] Loop error: " + msg);
    }

    private static boolean hasSavedRmsCredentials() {
        try {
            Class<?> clsAg = getGameClass("nro.ag");
            if (clsAg == null) return false;
            Method mLoadStr = getTypedMethod(clsAg, "d", true, String.class, String.class);
            if (mLoadStr == null) return false;
            Object accObj = mLoadStr.invoke(null, "acc");
            Object passObj = mLoadStr.invoke(null, "pass");
            String acc = (accObj != null) ? String.valueOf(accObj).trim() : "";
            String pass = (passObj != null) ? String.valueOf(passObj).trim() : "";
            return !acc.isEmpty() && !pass.isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isDownloadGraceActive() {
        long dl = lastDownloadClickMs;
        return dl > 0L && (System.currentTimeMillis() - dl < 35000L);
    }

    // Direct JVM Login & Server Switch (No emulator restart required)
    public static boolean directLogin(final String username, final String password, final int serverNum) {
        lastLoginError = "";
        try {
            final Class<?> clsAg = getGameClass("nro.ag");
            final Class<?> clsAk = getGameClass("nro.ak");
            final Class<?> clsE = getGameClass("nro.e");
            if (clsAg == null || clsAk == null || clsE == null) {
                lastLoginError = "Game chưa sẵn sàng để đăng nhập trực tiếp.";
                return false;
            }

            final String cleanUser = (username != null) ? username.trim().toLowerCase(Locale.ROOT) : "";
            final String cleanPass = (password != null) ? password.trim() : "";

            // Remember credentials in memory only (never write passwords to disk or logs) for auto-reconnect after maintenance
            if (!cleanUser.isEmpty() && !cleanPass.isEmpty()) {
                lastLoginUser = cleanUser;
                lastLoginPass = cleanPass;
            } else if (!cleanUser.isEmpty() && !cleanUser.equalsIgnoreCase(lastLoginUser)) {
                // Another account without a password: never reconnect with the previous account's credentials
                lastLoginUser = "";
                lastLoginPass = "";
            }
            if (serverNum > 0 && lastLoginServer != serverNum) {
                lastLoginServer = serverNum;
                saveAutoFarmState();
            }

            // 1. Validate & apply target server host/port/language/label BEFORE spawning worker
            // so caller can fall back cleanly to emulator restart if server arrays aren't ready yet.
            if (serverNum > 0) {
                if (!applySelectedServer(serverNum, true, false)) {
                    return false;
                }
            }

            // 2. Persist credentials inside active JVM RecordStore via nro.ag
            Method saveStr = getTypedMethod(clsAg, "b", true, void.class, String.class, String.class);
            Method saveInt = getTypedMethod(clsAg, "a", true, void.class, String.class, int.class);
            if (!cleanUser.isEmpty() && saveStr != null) {
                saveStr.invoke(null, "acc", cleanUser);
            }
            if (!cleanPass.isEmpty() && saveStr != null) {
                saveStr.invoke(null, "pass", cleanPass);
            }
            if (saveInt != null) {
                saveInt.invoke(null, "check", 1);
            }
            manualAccountSwitch = false;

            // 3. Spawn asynchronous worker inside JVM to disconnect old session, connect new server, and trigger LoginScr login
            synchronized (loginLock) {
                if (directLoginThread != null && directLoginThread.isAlive()) {
                    directLoginThread.interrupt();
                }
                Thread loginWorker = new Thread(
                    new GameBridgeAgent(TASK_DIRECT_LOGIN, null, cleanUser, cleanPass, serverNum, false, null, -1, null),
                    "NRO-DirectLogin-Worker"
                );
                loginWorker.setDaemon(true);
                directLoginThread = loginWorker;
                loginWorker.start();
            }
            return true;
        } catch (Throwable t) {
            lastLoginError = "Lỗi directLogin: " + t.getMessage();
            System.out.println("[BRIDGE] directLogin error: " + t);
            return false;
        }
    }

    private static void runDirectLoginWorker(String cleanUser, String cleanPass, int serverNum) {
        try {
            autoLaunchMidletIfNeeded();
            if (Thread.currentThread().isInterrupted()) return;
            Class<?> clsCr = getGameClass("nro.cr");
            Class<?> clsCJ = getGameClass("nro.cJ");
            Class<?> clsE = getGameClass("nro.e");
            stopXmap();
            dismissDialog();
            // Disconnect active session & switch to LoginScr
            if (clsE != null) {
                Method mH = getTypedMethod(clsE, "h", true, void.class);
                if (mH != null) mH.invoke(null);
            }
            // Clear nro.an.ae reconnect timestamp so nro.an.d() never silently drops the reconnect
            resetSessionConnectBackoff();
            Thread.sleep(350);
            if (Thread.currentThread().isInterrupted()) return;

            // Re-apply selected server host/port/language/label and open connection strictly to the NEW server
            if (serverNum > 0) {
                if (!applySelectedServer(serverNum, true, true)) {
                    System.out.println("[BRIDGE] DirectLogin-Worker aborted: " + lastLoginError);
                    return;
                }
                // Wait briefly (up to 1s) for TCP connection before triggering LoginScr.hS()
                for (int wi = 0; wi < 10; wi++) {
                    Thread.sleep(100);
                    if (Thread.currentThread().isInterrupted()) return;
                    if (isSessionConnected()) break;
                }
            }

            // Populate LoginScr TFields (e=user, b=pass) using type-safe reflection
            if (clsCr != null && clsCJ != null) {
                Field fLoginScr = getTypedFieldByTypeName(clsCr, "a", "nro.cJ");
                if (fLoginScr != null) {
                    Object loginScr = fLoginScr.get(null);
                    if (loginScr == null) {
                        loginScr = clsCJ.getDeclaredConstructor().newInstance();
                        fLoginScr.set(null, loginScr);
                    }
                    if (cleanUser != null && !cleanUser.isEmpty()) {
                        Field fUser = getTypedFieldByTypeName(clsCJ, "e", "nro.au");
                        Object tfUser = (fUser != null) ? fUser.get(loginScr) : null;
                        if (tfUser != null) {
                            Method mT = getTypedMethod(tfUser.getClass(), "t", false, void.class, String.class);
                            if (mT != null) mT.invoke(tfUser, cleanUser);
                        }
                    }
                    if (cleanPass != null && !cleanPass.isEmpty()) {
                        Field fPass = getTypedFieldByTypeName(clsCJ, "b", "nro.au");
                        Object tfPass = (fPass != null) ? fPass.get(loginScr) : null;
                        if (tfPass != null) {
                            Method mT = getTypedMethod(tfPass.getClass(), "t", false, void.class, String.class);
                            if (mT != null) mT.invoke(tfPass, cleanPass);
                        }
                    }
                }
            }

            // Trigger LoginScr.cR() + LoginScr.hS() via nro.e.j()
            Method mJ = (clsE != null) ? getTypedMethod(clsE, "j", true, void.class) : null;
            if (mJ != null) mJ.invoke(null);
            System.out.println("[BRIDGE] Direct JVM Login triggered for user=" + (cleanUser != null && !cleanUser.isEmpty() ? cleanUser : "<saved_rms>") + ", server=" + serverNum);

            // Wait up to 12s for server handshake / resource download to complete before retrying login.
            // Retrying at 4.5s interrupts in-progress cmd -28/-77/-93 packets on cold server switches!
            for (int i = 0; i < 24; i++) {
                Thread.sleep(500);
                if (Thread.currentThread().isInterrupted()) return;
                Map<String, Object> st = getStatus();
                if (Boolean.TRUE.equals(st.get("in_game"))) {
                    return;
                }
            }
            // Only retry if the socket session is no longer connected
            boolean stillConnected = isSessionConnected();
            if (!Thread.currentThread().isInterrupted() && !stillConnected && mJ != null) {
                System.out.println("[BRIDGE] DirectLogin-Worker: session disconnected after 12s, retrying login once...");
                if (clsE != null) {
                    Method mH = getTypedMethod(clsE, "h", true, void.class);
                    if (mH != null) mH.invoke(null);
                }
                resetSessionConnectBackoff();
                Thread.sleep(250);
                if (serverNum > 0) {
                    applySelectedServer(serverNum, true, true);
                    for (int wi = 0; wi < 8; wi++) {
                        Thread.sleep(100);
                        if (Thread.currentThread().isInterrupted()) return;
                        if (isSessionConnected()) break;
                    }
                }
                mJ.invoke(null);
            }
        } catch (InterruptedException ie) {
            System.out.println("[BRIDGE] DirectLogin-Worker superseded by newer login request.");
        } catch (Throwable t) {
            System.out.println("[BRIDGE] DirectLogin-Worker error: " + t);
        }
    }

    // Direct JVM Canvas Framebuffer Screenshot (240x360 JPEG) + Reusable Buffer & Delta Hash
    private static volatile Component cachedCanvasComp = null;
    private static BufferedImage reusableFrameImg = null;
    private static ByteArrayOutputStream reusableJpegBaos = null;
    private static ImageWriter cachedJpegWriter = null;
    private static long lastFrameHash = 0L;
    private static long lastFrameSeq = 0L;
    private static int lastFrameQuality = -1;
    private static byte[] lastFrameJpeg = null;
    private static final byte[] NOT_MODIFIED_SENTINEL = new byte[0];

    private static Component findDisplayCanvas(Container root) {
        if (root == null) return null;
        String clsName = root.getClass().getName();
        if (clsName.contains("SwingDisplayComponent") || (root.getWidth() == 240 && root.getHeight() == 360)) {
            return root;
        }
        Component[] children = root.getComponents();
        for (int i = 0; i < children.length; i++) {
            Component c = children[i];
            String cName = c.getClass().getName();
            if (cName.contains("SwingDisplayComponent") || (c.getWidth() == 240 && c.getHeight() == 360)) {
                return c;
            }
            if (c instanceof Container) {
                Component found = findDisplayCanvas((Container) c);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static long hashFramePixels(BufferedImage img) {
        try {
            if (img != null && img.getRaster().getDataBuffer() instanceof DataBufferInt) {
                int[] pixels = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
                long h = 0xcbf29ce484222325L;
                for (int i = 0; i < pixels.length; i++) {
                    h ^= (pixels[i] & 0xffffffffL);
                    h *= 0x100000001b3L;
                }
                return h;
            }
        } catch (Throwable ignored) {}
        return System.nanoTime();
    }

    private static Component resolveCanvasComponent() {
        Component comp = cachedCanvasComp;
        if (comp == null || !comp.isDisplayable() || comp.getWidth() <= 0 || comp.getHeight() <= 0) {
            Window[] windows = Window.getWindows();
            for (int i = 0; i < windows.length; i++) {
                if (windows[i].isShowing()) {
                    comp = findDisplayCanvas(windows[i]);
                    if (comp != null) {
                        cachedCanvasComp = comp;
                        break;
                    }
                }
            }
        }
        return comp;
    }

    public static byte[] captureFrameBytes(int quality, long sinceSeq, long[] outSeq) {
        int q = Math.max(30, Math.min(95, quality));
        synchronized (screenshotLock) {
            try {
                Component comp = resolveCanvasComponent();
                if (comp == null) return null;

                if (reusableFrameImg == null) {
                    reusableFrameImg = new BufferedImage(240, 360, BufferedImage.TYPE_INT_RGB);
                }
                Graphics2D g2 = reusableFrameImg.createGraphics();
                try {
                    comp.paint(g2);
                } finally {
                    g2.dispose();
                }

                long hash = hashFramePixels(reusableFrameImg);
                if (lastFrameSeq > 0L && hash == lastFrameHash) {
                    if (outSeq != null && outSeq.length > 0) outSeq[0] = lastFrameSeq;
                    if (sinceSeq == lastFrameSeq && lastFrameQuality == q) {
                        return NOT_MODIFIED_SENTINEL;
                    }
                    if (lastFrameJpeg != null && lastFrameQuality == q && lastFrameJpeg.length > 200) {
                        return lastFrameJpeg;
                    }
                } else {
                    lastFrameSeq++;
                    lastFrameHash = hash;
                }

                if (reusableJpegBaos == null) {
                    reusableJpegBaos = new ByteArrayOutputStream(16384);
                } else {
                    reusableJpegBaos.reset();
                }

                byte[] bytes = null;
                MemoryCacheImageOutputStream mcios = null;
                try {
                    if (cachedJpegWriter == null) {
                        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
                        if (writers.hasNext()) {
                            cachedJpegWriter = writers.next();
                        }
                    }
                    if (cachedJpegWriter != null) {
                        mcios = new MemoryCacheImageOutputStream(reusableJpegBaos);
                        ImageWriteParam param = cachedJpegWriter.getDefaultWriteParam();
                        if (param.canWriteCompressed()) {
                            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                            param.setCompressionQuality(q / 100.0f);
                        }
                        cachedJpegWriter.setOutput(mcios);
                        cachedJpegWriter.write(null, new IIOImage(reusableFrameImg, null, null), param);
                        mcios.flush();
                        bytes = reusableJpegBaos.toByteArray();
                    } else {
                        ImageIO.write(reusableFrameImg, "jpg", reusableJpegBaos);
                        bytes = reusableJpegBaos.toByteArray();
                    }
                } catch (Throwable encodeErr) {
                    if (cachedJpegWriter != null) {
                        try { cachedJpegWriter.dispose(); } catch (Throwable ignored) {}
                        cachedJpegWriter = null;
                    }
                    reusableJpegBaos.reset();
                    ImageIO.write(reusableFrameImg, "jpg", reusableJpegBaos);
                    bytes = reusableJpegBaos.toByteArray();
                } finally {
                    if (cachedJpegWriter != null) {
                        try { cachedJpegWriter.setOutput(null); } catch (Throwable ignored) {}
                    }
                    if (mcios != null) {
                        try { mcios.close(); } catch (Throwable ignored) {}
                    }
                }

                if (bytes != null && bytes.length > 200) {
                    lastFrameJpeg = bytes;
                    lastFrameQuality = q;
                    if (outSeq != null && outSeq.length > 0) outSeq[0] = lastFrameSeq;
                    return bytes;
                }
                return null;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    public static byte[] captureScreenshotJpeg() {
        byte[] bytes = captureFrameBytes(70, -1L, null);
        return (bytes != null && bytes != NOT_MODIFIED_SENTINEL && bytes.length > 200) ? bytes : null;
    }

    // Execute a supported mod action directly without opening the game's chat UI.
    public static boolean executeModAction(String cmd) {
        if (cmd == null || cmd.trim().isEmpty()) return false;
        cmd = cmd.trim();
        String lower = cmd.toLowerCase(Locale.ROOT);
        boolean handled = false;
        try {
            // 1. Open Xmap menu via nro.f.a().o()
            if ("xmap".equals(lower)) {
                ensureModControllerInitialized();
                Class<?> clsF = getGameClass("nro.F");
                if (clsF != null) {
                    Field fStepDelay = getTypedField(clsF, "J", long.class);
                    if (fStepDelay != null && fStepDelay.getLong(null) < 1000L) {
                        fStepDelay.setLong(null, 1000L);
                    }
                    Field fMoveMode = getTypedField(clsF, "y", byte.class);
                    if (fMoveMode != null && fMoveMode.getByte(null) == 0) {
                        fMoveMode.setByte(null, (byte) 1);
                    }
                }
                Class<?> clsCr = getGameClass("nro.cr");
                Object menuInst = null;
                if (clsCr != null) {
                    Field fMenu = getTypedFieldByTypeName(clsCr, "b", "nro.aa");
                    if (fMenu != null) menuInst = fMenu.get(null);
                }
                if (menuInst == null || getMyChar() == null) {
                    System.out.println("[BRIDGE] Cannot open Xmap menu: not in game or menu not initialized");
                    return false;
                }
                Class<?> cls_f = getGameClass("nro.f");
                if (cls_f != null) {
                    Method mA = getTypedMethodByReturnName(cls_f, "a", true, "nro.f");
                    Object inst_f = (mA != null) ? mA.invoke(null) : null;
                    if (inst_f != null) {
                        Method mO = getTypedMethod(cls_f, "o", false, void.class);
                        if (mO != null) {
                            mO.invoke(inst_f);
                            repaintDisplay();
                            System.out.println("[BRIDGE] Opened Xmap menu via nro.f.a().o()");
                            return true;
                        }
                    }
                }
                return false;
            }

            // 2. Open Hùng Hero Settings / Lọc Đồ Menu ("cd") via nro.G.a().aK()
            if ("cd".equals(lower) || "menu".equals(lower)) {
                ensureModControllerInitialized();
                Class<?> clsG = getGameClass("nro.G");
                if (clsG != null) {
                    Method mA = getTypedMethodByReturnName(clsG, "a", true, "nro.G");
                    Object instG = (mA != null) ? mA.invoke(null) : null;
                    if (instG != null) {
                        Method mAk = getTypedMethod(clsG, "aK", false, void.class);
                        if (mAk != null) mAk.invoke(instG);
                        System.out.println("[BRIDGE] Opened Hùng Hero Mod Menu via nro.G.a().aK()");
                        return true;
                    }
                }
            }

            // 3. Use Capsule ("cs") via nro.G.a().a(2, null)
            if ("cs".equals(lower)) {
                ensureModControllerInitialized();
                Class<?> clsG = getGameClass("nro.G");
                if (clsG != null) {
                    Method mA = getTypedMethodByReturnName(clsG, "a", true, "nro.G");
                    Object instG = (mA != null) ? mA.invoke(null) : null;
                    if (instG != null) {
                        Method mAct = getTypedMethod(clsG, "a", false, void.class, int.class, Object.class);
                        if (mAct != null) mAct.invoke(instG, 2, null);
                        System.out.println("[BRIDGE] Used Capsule via nro.G.a().a(2, null)");
                        return true;
                    }
                }
            }

            // 4. Use Porata Earring ("bt" / "bongtai") via nro.G.a().a(3, null)
            if ("bt".equals(lower) || "bongtai".equals(lower)) {
                ensureModControllerInitialized();
                Class<?> clsG = getGameClass("nro.G");
                if (clsG != null) {
                    Method mA = getTypedMethodByReturnName(clsG, "a", true, "nro.G");
                    Object instG = (mA != null) ? mA.invoke(null) : null;
                    if (instG != null) {
                        Method mAct = getTypedMethod(clsG, "a", false, void.class, int.class, Object.class);
                        if (mAct != null) mAct.invoke(instG, 3, null);
                        System.out.println("[BRIDGE] Used Porata via nro.G.a().a(3, null)");
                        return true;
                    }
                }
            }

            // 5. Direct Zone Switch ("k<zone>")
            if (lower.startsWith("k") && lower.length() > 1 && Character.isDigit(lower.charAt(1))) {
                try {
                    ensureModControllerInitialized();
                    int targetZone = Integer.parseInt(lower.substring(1).trim());
                    boolean sent = false;
                    // Direct network packet via nro.am.a().K(targetZone)
                    Class<?> clsAm = getGameClass("nro.am");
                    if (clsAm != null) {
                        Method mA = getTypedMethodByReturnName(clsAm, "a", true, "nro.am");
                        Object instAm = (mA != null) ? mA.invoke(null) : null;
                        if (instAm != null) {
                            Method mK = getTypedMethod(clsAm, "K", false, void.class, int.class);
                            if (mK != null) {
                                mK.invoke(instAm, targetZone);
                                sent = true;
                            }
                        }
                    }
                    // In-game mod zone tracker via nro.q.f(targetZone)
                    Class<?> clsQ = getGameClass("nro.q");
                    if (clsQ != null) {
                        Method mF = getTypedMethod(clsQ, "f", true, void.class, int.class);
                        if (mF != null) {
                            mF.invoke(null, targetZone);
                            sent = true;
                        }
                    }
                    if (sent) {
                        autoFarmZone = targetZone;
                        updateGobackTarget(-1, targetZone);
                        System.out.println("[BRIDGE] Switched to Zone " + targetZone + " via direct nro.am.K and nro.q.f");
                        return true;
                    }
                } catch (Throwable t) {
                    System.out.println("[BRIDGE] Error switching zone: " + t);
                }
            }

            // 5b. Direct Speed Set ("s<speed>", e.g. "s20") via nro.F.I
            if (lower.startsWith("s") && lower.length() > 1 && Character.isDigit(lower.charAt(1))) {
                try {
                    ensureModControllerInitialized();
                    int spd = Integer.parseInt(lower.substring(1).trim());
                    Class<?> clsF = getGameClass("nro.F");
                    if (clsF != null) {
                        Field fSpd = getTypedField(clsF, "I", int.class);
                        if (fSpd != null) fSpd.setInt(null, spd);
                        Method aMeth = getTypedMethodByReturnName(clsF, "a", true, "nro.F");
                        Object instF = (aMeth != null) ? aMeth.invoke(null) : null;
                        if (instF != null) {
                            Method dMeth = getTypedMethod(clsF, "d", false, boolean.class, String.class);
                            if (dMeth != null) dMeth.invoke(instF, lower);
                        }
                        return true;
                    }
                } catch (Throwable ignored) {}
            }

            // 6. Direct TDLT chip toggle (setModFlag handles gb dependency & syncInGameTdltState once)
            if ("tdlt".equals(lower)) {
                Boolean curTdlt = getModFlag("tdlt");
                boolean turnOn = (curTdlt == null || !curTdlt.booleanValue());
                return setModFlag("tdlt", turnOn);
            }

            // 7. Direct Tàn Sát chip toggle
            if ("ts".equals(lower) || "ats".equals(lower)) {
                Boolean curTs = getModFlag("ts");
                boolean turnOn = (curTs == null || !curTs.booleanValue());
                return setModFlag("ts", turnOn);
            }

            // 8. Direct Goback chip toggle
            if ("gb".equals(lower)) {
                Boolean curGb = getModFlag("gb");
                boolean turnOn = (curGb == null || !curGb.booleanValue());
                boolean ok = setModFlag("gb", turnOn);
                if (ok && turnOn) {
                    updateGobackTarget(-1, -1);
                }
                return ok;
            }

            Boolean beforeFlag = getModFlag(lower);

            // 7. Invoke the Hùng Hero command handler (nro.F.a().d(cmd) / e(cmd))
            try {
                Class<?> clsF = getGameClass("nro.F");
                if (clsF != null) {
                    Method aMeth = getTypedMethodByReturnName(clsF, "a", true, "nro.F");
                    Object instF = (aMeth != null) ? aMeth.invoke(null) : null;
                    if (instF != null) {
                        try {
                            Method dMeth = getTypedMethod(clsF, "d", false, boolean.class, String.class);
                            Object resD = (dMeth != null) ? dMeth.invoke(instF, lower) : null;
                            if (Boolean.TRUE.equals(resD)) {
                                handled = true;
                            }
                        } catch (Throwable ignored) {}
                        if (!handled) {
                            try {
                                Method eMeth = getTypedMethod(clsF, "e", false, boolean.class, String.class);
                                Object resE = (eMeth != null) ? eMeth.invoke(instF, lower) : null;
                                if (Boolean.TRUE.equals(resE)) handled = true;
                            } catch (Throwable ignored) {}
                        }
                        System.out.println("[BRIDGE] Executed nro.F cmd [" + lower + "] -> " + handled);
                    }
                }
            } catch (Throwable ignored) {}

            // Guarantee toggle for known boolean mod flags even if nro.ct.b chat popup threw an exception
            if (beforeFlag != null) {
                Boolean afterFlag = getModFlag(lower);
                if (!handled || beforeFlag.equals(afterFlag)) {
                    String[] target = resolveModFlagTarget(lower);
                    if (target != null) {
                        Class<?> tCls = getGameClass(target[0]);
                        if (tCls != null) {
                            Field f = getTypedField(tCls, target[1], boolean.class);
                            if (f != null) {
                                f.setBoolean(null, !beforeFlag.booleanValue());
                                handled = true;
                            }
                        }
                    }
                }
            }

            if (handled && "gb".equals(lower) && Boolean.TRUE.equals(getModFlag("gb"))) {
                updateGobackTarget(-1, -1);
            }

            if (handled && "kvt".equals(lower) && Boolean.TRUE.equals(getModFlag("kvt"))) {
                try {
                    Class<?> clsH = getGameClass("nro.h");
                    Class<?> clsAv = getGameClass("nro.av");
                    Class<?> clsCd = getGameClass("nro.cd");
                    Object myChar = getMyChar();
                    if (clsH != null && clsAv != null && clsCd != null) {
                        Field fMap = getTypedField(clsAv, "h", int.class);
                        Field fQ = getTypedField(clsH, "q", int.class);
                        Field fO = getTypedField(clsH, "o", int.class);
                        Field fP = getTypedField(clsH, "p", int.class);
                        if (fMap != null && fQ != null) fQ.setInt(null, fMap.getInt(null));
                        if (myChar != null && fO != null && fP != null) {
                            Field fCx = getTypedField(clsCd, "gv", int.class);
                            Field fCy = getTypedField(clsCd, "gA", int.class);
                            if (fCx != null) fO.setInt(null, fCx.getInt(myChar));
                            if (fCy != null) fP.setInt(null, fCy.getInt(myChar));
                        }
                    }
                } catch (Throwable ignored) {}
            }

            // Sync in-game TDLT flag if "tdlt" was toggled
            if (handled && "tdlt".equals(lower)) {
                Boolean nowTdlt = getModFlag("tdlt");
                if (nowTdlt != null) {
                    syncInGameTdltState(nowTdlt.booleanValue());
                }
            }
        } catch (Throwable t) {
            System.out.println("[BRIDGE] executeModAction error for [" + cmd + "]: " + t);
        }
        return handled;
    }

    // Legacy custom-command route: direct mod action first, then game chat pipeline.
    public static boolean executeChatCmd(String cmd) {
        if (executeModAction(cmd)) return true;
        try {
            Class<?> clsAm = getGameClass("nro.am");
            if (clsAm != null) {
                Method aMeth = getTypedMethodByReturnName(clsAm, "a", true, "nro.am");
                Object instAm = (aMeth != null) ? aMeth.invoke(null) : null;
                if (instAm != null) {
                    Method pMeth = getTypedMethod(clsAm, "p", false, void.class, String.class);
                    if (pMeth != null) {
                        pMeth.invoke(instAm, cmd.trim());
                        System.out.println("[BRIDGE] Executed via nro.am.a().p [" + cmd + "]");
                        return true;
                    }
                }
            }
        } catch (Throwable t) {
            System.out.println("[BRIDGE] executeChatCmd error for [" + cmd + "]: " + t);
        }
        return false;
    }

    private static int getSkillTemplateId(Object skill) {
        if (skill == null) return -1;
        try {
            Field fA = getTypedFieldByTypeName(skill.getClass(), "a", "nro.ar");
            if (fA == null) return -1;
            Object tmpl = fA.get(skill);
            if (tmpl == null) return -1;
            Field fS = getTypedField(tmpl.getClass(), "S", byte.class);
            if (fS == null) return -1;
            return fS.getByte(tmpl);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String getSkillTemplateName(Object skill) {
        if (skill == null) return "";
        try {
            Field fA = getTypedFieldByTypeName(skill.getClass(), "a", "nro.ar");
            if (fA == null) return "";
            Object tmpl = fA.get(skill);
            if (tmpl == null) return "";
            Field fB = getTypedField(tmpl.getClass(), "b", String.class);
            if (fB == null) return "";
            Object name = fB.get(tmpl);
            return (name instanceof String) ? (String) name : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static boolean isBasicMeleeSkill(Object skill) {
        int skillId = getSkillTemplateId(skill);
        if (skillId < 0) return false;
        String rawName = getSkillTemplateName(skill);
        String normalized = Normalizer.normalize(rawName, Normalizer.Form.NFD)
            .replaceAll("\\p{M}+", "")
            .replace('đ', 'd').replace('Đ', 'D')
            .trim().toLowerCase(Locale.ROOT);
        return skillId == 0 || skillId == 2 || skillId == 4 || skillId == 17
            || normalized.startsWith("dragon")
            || normalized.startsWith("demon")
            || normalized.startsWith("galick")
            || normalized.equals("dam") || normalized.startsWith("dam ") || normalized.startsWith("dam-")
            || normalized.startsWith("lien hoan");
    }

    // Hùng Hero's auto-farm needs the primary melee/punch skill added to its auto-skill list (nro.j.a)
    // AND present in the active hotbar (nro.ct.c / nro.ct.d), with nro.j.b drained so nro.j.E() doesn't wipe it.
    public static int configurePunchSkill() {
        try {
            Class<?> clsCr = getGameClass("nro.cr");
            Class<?> clsCt = getGameClass("nro.ct");
            Class<?> clsJ = getGameClass("nro.j");
            Class<?> clsCd = getGameClass("nro.cd");
            if (clsCr == null || clsCt == null || clsJ == null) return 1;

            // 0. Ensure nro.F singleton is initialized first so nro.F.aE() -> nro.j.I() has already run
            try {
                Class<?> clsF = getGameClass("nro.F");
                if (clsF != null) {
                    Method mFa = getTypedMethodByReturnName(clsF, "a", true, "nro.F");
                    if (mFa != null) mFa.invoke(null);
                }
            } catch (Throwable ignored) {}

            // 1. Drain nro.j.b via nro.j.E() first so nro.j.E() never overwrites nro.j.a with nulls later
            try {
                Method mE = getTypedMethod(clsJ, "E", true, void.class);
                if (mE != null) mE.invoke(null);
            } catch (Throwable ignored) {}

            Field fAutoA = getTypedField(clsJ, "a", Vector.class);
            Field fAutoB = getTypedField(clsJ, "b", Vector.class);
            if (fAutoB != null) {
                Vector pendingB = (Vector) fAutoB.get(null);
                if (pendingB != null && pendingB.size() > 0) {
                    pendingB.removeAllElements();
                }
            }
            if (fAutoA == null) return 1;
            Vector autoSkills = (Vector) fAutoA.get(null);
            if (autoSkills == null) return 1;

            // Ensure autoSkills has exactly 10 slots as required by nro.j.F() / nro.j.I() ("listSkillsAuto")
            while (autoSkills.size() < 10) {
                autoSkills.addElement(null);
            }
            while (autoSkills.size() > 10) {
                autoSkills.removeElementAt(autoSkills.size() - 1);
            }

            // Clear stuck Auto-Pick moving flag (nro.i.m) if Auto-Pick is off so nro.j.H() is never blocked
            try {
                Class<?> clsI = getGameClass("nro.i");
                if (clsI != null) {
                    Field fIl = getTypedField(clsI, "l", boolean.class);
                    Field fIm = getTypedField(clsI, "m", boolean.class);
                    if (fIm != null && (fIl == null || !fIl.getBoolean(null))) {
                        fIm.setBoolean(null, false);
                    }
                }
            } catch (Throwable ignored) {}

            Field fCs = getTypedField(clsCr, "cS", boolean.class);
            boolean alternateSkillSet = (fCs != null) && fCs.getBoolean(null);
            Field fHotbarC = getTypedFieldByTypeName(clsCt, "c", "nro.ao[]");
            Field fHotbarD = getTypedFieldByTypeName(clsCt, "d", "nro.ao[]");
            Object[] hotbarC = (fHotbarC != null) ? (Object[]) fHotbarC.get(null) : null;
            Object[] hotbarD = (fHotbarD != null) ? (Object[]) fHotbarD.get(null) : null;
            Object[] activeHotbar = alternateSkillSet ? hotbarC : hotbarD;
            Object[] backupHotbar = alternateSkillSet ? hotbarD : hotbarC;

            Object chosenSkill = null;
            int chosenIndex = 0;

            // Search activeHotbar then backupHotbar for basic melee skill
            Object[][] bars = new Object[][]{activeHotbar, backupHotbar};
            for (int b = 0; b < bars.length && chosenSkill == null; b++) {
                Object[] bar = bars[b];
                if (bar == null) continue;
                for (int i = 0; i < bar.length; i++) {
                    if (bar[i] != null && isBasicMeleeSkill(bar[i])) {
                        chosenSkill = bar[i];
                        chosenIndex = i;
                        break;
                    }
                }
            }

            // Fallback: any non-null skill in activeHotbar or backupHotbar
            for (int b = 0; b < bars.length && chosenSkill == null; b++) {
                Object[] bar = bars[b];
                if (bar == null) continue;
                for (int i = 0; i < bar.length; i++) {
                    if (bar[i] != null && getSkillTemplateId(bar[i]) >= 0) {
                        chosenSkill = bar[i];
                        chosenIndex = i;
                        break;
                    }
                }
            }

            // Fallback: character's learned skill list (nro.cd.b().L) or active skill (nro.cd.b().d)
            Object myChar = getMyChar();
            if (chosenSkill == null && myChar != null && clsCd != null) {
                Field fL = getTypedFieldByTypeName(clsCd, "L", "nro.cS");
                if (fL != null) {
                    Vector learned = (Vector) fL.get(myChar);
                    if (learned != null) {
                        for (int i = 0; i < learned.size(); i++) {
                            Object s = learned.elementAt(i);
                            if (s != null && isBasicMeleeSkill(s)) {
                                chosenSkill = s;
                                chosenIndex = 0;
                                break;
                            }
                        }
                        if (chosenSkill == null && learned.size() > 0) {
                            chosenSkill = learned.elementAt(0);
                            chosenIndex = 0;
                        }
                    }
                }
                if (chosenSkill == null) {
                    Field fD = getTypedFieldByTypeName(clsCd, "d", "nro.ao");
                    if (fD != null) {
                        chosenSkill = fD.get(myChar);
                        chosenIndex = 0;
                    }
                }
            }

            if (chosenSkill == null) return 1;

            int skillId = getSkillTemplateId(chosenSkill);
            String skillName = getSkillTemplateName(chosenSkill);

            // 1. Mark skill ready to attack via nro.j.a(chosenSkill)
            try {
                Method mJa = getTypedMethod(clsJ, "a", true, void.class, chosenSkill.getClass());
                if (mJa != null) {
                    mJa.invoke(null, chosenSkill);
                } else {
                    Field fBu = getTypedField(chosenSkill.getClass(), "bu", boolean.class);
                    if (fBu != null) fBu.setBoolean(chosenSkill, true);
                    Field fAf = getTypedField(chosenSkill.getClass(), "af", long.class);
                    if (fAf != null) fAf.setLong(chosenSkill, System.currentTimeMillis());
                }
            } catch (Throwable ignored) {}

            // 2. Put chosenSkill in nro.j.a[0]
            autoSkills.removeAllElements();
            autoSkills.addElement(chosenSkill);
            for (int i = 1; i < 10; i++) {
                autoSkills.addElement(null);
            }

            // 3. Populate nro.j.b with chosenSkillId so nro.j.E() NEVER wipes nro.j.a to all nulls!
            if (fAutoB != null) {
                Vector pendingB = (Vector) fAutoB.get(null);
                if (pendingB != null) {
                    pendingB.removeAllElements();
                    pendingB.addElement(Integer.valueOf(skillId));
                    for (int i = 1; i < 10; i++) {
                        pendingB.addElement(Integer.valueOf(-1));
                    }
                }
            }

            // 4. Persist into RMS "listSkillsAuto"
            try {
                Class<?> clsAg = getGameClass("nro.ag");
                Class<?> clsY = getGameClass("nro.Y");
                if (clsAg != null && clsY != null) {
                    Method mYb = getTypedMethod(clsY, "b", true, String.class, String.class);
                    if (mYb != null) {
                        String rmsKey = (String) mYb.invoke(null, "\u0004\u001c\u001d\u0013;\u000e\u001b\u0003\u0004\u0006/\u0012\u001c\n");
                        Method mSave = getTypedMethod(clsAg, "b", true, void.class, String.class, String.class);
                        if (mSave != null && rmsKey != null) {
                            mSave.invoke(null, rmsKey, skillId + ",-1,-1,-1,-1,-1,-1,-1,-1,-1,");
                        }
                    }
                }
            } catch (Throwable ignored) {}

            // 5. Ensure hotbarC[0] and hotbarD[0] have chosenSkill
            if (hotbarC != null && hotbarC.length > 0) hotbarC[0] = chosenSkill;
            if (hotbarD != null && hotbarD.length > 0) hotbarD[0] = chosenSkill;

            // 6. Ensure character selected skill (myChar.d) is chosenSkill
            if (myChar != null && clsCd != null) {
                Field fCharSkill = getTypedFieldByTypeName(clsCd, "d", "nro.ao");
                if (fCharSkill != null) {
                    fCharSkill.set(myChar, chosenSkill);
                }
            }

            // 7. Clear any stuck pick / hold flags
            try {
                Class<?> clsI = getGameClass("nro.i");
                if (clsI != null) {
                    Field fIm = getTypedField(clsI, "m", boolean.class);
                    if (fIm != null) fIm.setBoolean(null, false);
                }
                if (myChar != null) {
                    Field fCtChar = getTypedField(myChar.getClass(), "ct", boolean.class);
                    if (fCtChar != null) fCtChar.setBoolean(myChar, false);
                }
            } catch (Throwable ignored) {}

            System.out.println("[BRIDGE] Configured melee skill [" + skillName + "] (id=" + skillId + ") in nro.j.a[0]");

            return chosenIndex + 1;
        } catch (Throwable t) {
            System.out.println("[BRIDGE] configurePunchSkill error: " + t);
            return 1;
        }
    }

    // Assign / remove / toggle a learned skill in Hùng Hero's 10-slot auto-skill list (nro.j.a) by exact templateId.
    // Never confuses myChar.L index with hotbar slot, and never accidentally toggles Tàn Sát off.
    private static volatile String lastSkillError = "";

    public static synchronized boolean assignAutoSkill(int templateId, String mode, int slot1Based) {
        lastSkillError = "";
        try {
            if (templateId < 0) {
                lastSkillError = "ID chiêu thức không hợp lệ.";
                return false;
            }
            if (!isMidletLoaded() || getMyChar() == null) {
                lastSkillError = "Chưa vào trong game.";
                return false;
            }
            ensureModControllerInitialized();
            Class<?> clsJ = getGameClass("nro.j");
            Class<?> clsCd = getGameClass("nro.cd");
            Class<?> clsCt = getGameClass("nro.ct");
            Class<?> clsCr = getGameClass("nro.cr");
            if (clsJ == null) {
                lastSkillError = "Không tìm thấy lớp Auto Skill (nro.j).";
                return false;
            }

            // Drain pending queue nro.j.b so nro.j.E() doesn't overwrite our assignment later
            try {
                Method mE = getTypedMethod(clsJ, "E", true, void.class);
                if (mE != null) mE.invoke(null);
            } catch (Throwable ignored) {}
            Field fAutoB = getTypedField(clsJ, "b", Vector.class);
            if (fAutoB != null) {
                Vector pendingB = (Vector) fAutoB.get(null);
                if (pendingB != null && pendingB.size() > 0) pendingB.removeAllElements();
            }

            Field fAutoA = getTypedField(clsJ, "a", Vector.class);
            if (fAutoA == null) {
                lastSkillError = "Không tìm thấy danh sách Auto Skill (nro.j.a).";
                return false;
            }
            Vector autoSkills = (Vector) fAutoA.get(null);
            if (autoSkills == null) {
                lastSkillError = "Danh sách Auto Skill chưa khởi tạo.";
                return false;
            }
            while (autoSkills.size() < 10) autoSkills.addElement(null);
            while (autoSkills.size() > 10) autoSkills.removeElementAt(autoSkills.size() - 1);

            String m = (mode != null) ? mode.trim().toLowerCase(Locale.ROOT) : "toggle";
            int targetIdx = Math.max(0, Math.min(9, slot1Based - 1));

            // Check if already present in autoSkills
            int existingIdx = -1;
            for (int i = 0; i < autoSkills.size(); i++) {
                if (getSkillTemplateId(autoSkills.elementAt(i)) == templateId) {
                    existingIdx = i;
                    break;
                }
            }

            if ("remove".equals(m) || ("toggle".equals(m) && existingIdx >= 0)) {
                int removed = 0;
                for (int i = 0; i < autoSkills.size(); i++) {
                    if (getSkillTemplateId(autoSkills.elementAt(i)) == templateId) {
                        autoSkills.setElementAt(null, i);
                        removed++;
                    }
                }
                if (removed == 0) {
                    return true;
                }
                try {
                    Method mF = getTypedMethod(clsJ, "F", true, void.class);
                    if (mF != null) mF.invoke(null);
                } catch (Throwable ignored) {}
                System.out.println("[BRIDGE] Removed skill id=" + templateId + " from autoSkills (" + removed + " slot(s))");
                return true;
            }

            // Locate exact learned skill object by templateId in myChar.L, then active/backup hotbars
            Object chosenSkill = null;
            Object myChar = getMyChar();
            if (clsCd != null && myChar != null) {
                Field fL = getTypedFieldByTypeName(clsCd, "L", "nro.cS");
                if (fL != null) {
                    Vector learned = (Vector) fL.get(myChar);
                    if (learned != null) {
                        for (int i = 0; i < learned.size(); i++) {
                            Object s = learned.elementAt(i);
                            if (s != null && getSkillTemplateId(s) == templateId) {
                                chosenSkill = s;
                                break;
                            }
                        }
                    }
                }
            }
            if (chosenSkill == null && clsCt != null && clsCr != null) {
                Field fCs = getTypedField(clsCr, "cS", boolean.class);
                boolean alt = (fCs != null) && fCs.getBoolean(null);
                Field fC = getTypedFieldByTypeName(clsCt, "c", "nro.ao[]");
                Field fD = getTypedFieldByTypeName(clsCt, "d", "nro.ao[]");
                Object[][] bars = new Object[][]{
                    alt ? (fC != null ? (Object[]) fC.get(null) : null) : (fD != null ? (Object[]) fD.get(null) : null),
                    alt ? (fD != null ? (Object[]) fD.get(null) : null) : (fC != null ? (Object[]) fC.get(null) : null)
                };
                for (int b = 0; b < bars.length && chosenSkill == null; b++) {
                    Object[] bar = bars[b];
                    if (bar == null) continue;
                    for (int i = 0; i < bar.length; i++) {
                        if (bar[i] != null && getSkillTemplateId(bar[i]) == templateId) {
                            chosenSkill = bar[i];
                            break;
                        }
                    }
                }
            }
            if (chosenSkill == null) {
                lastSkillError = "Nhân vật chưa học chiêu thức có ID=" + templateId + ".";
                return false;
            }

            if ("primary".equals(m) || "set".equals(m)) {
                // Remove duplicates from other slots so the skill lives cleanly in targetIdx
                for (int i = 0; i < autoSkills.size(); i++) {
                    if (i != targetIdx && getSkillTemplateId(autoSkills.elementAt(i)) == templateId) {
                        autoSkills.setElementAt(null, i);
                    }
                }
                // If placing into primary slot 0 and slot 0 holds another skill, shift it to an empty slot instead of losing it
                Object displaced = autoSkills.elementAt(targetIdx);
                autoSkills.setElementAt(chosenSkill, targetIdx);
                if ("primary".equals(m) && displaced != null && getSkillTemplateId(displaced) != templateId) {
                    for (int i = 0; i < autoSkills.size(); i++) {
                        if (i != targetIdx && autoSkills.elementAt(i) == null) {
                            autoSkills.setElementAt(displaced, i);
                            break;
                        }
                    }
                }
            } else {
                // "add" or "toggle" (when not present): reuse first empty slot, fallback targetIdx
                if (existingIdx < 0) {
                    int emptyIdx = -1;
                    for (int i = 0; i < autoSkills.size(); i++) {
                        if (autoSkills.elementAt(i) == null) {
                            emptyIdx = i;
                            break;
                        }
                    }
                    autoSkills.setElementAt(chosenSkill, emptyIdx >= 0 ? emptyIdx : targetIdx);
                }
            }

            // Persist via nro.j.F() ("listSkillsAuto")
            try {
                Method mF = getTypedMethod(clsJ, "F", true, void.class);
                if (mF != null) mF.invoke(null);
            } catch (Throwable ignored) {}

            // Immediately sync myChar.d so in-game TDLT (nro.ct.cT) also switches off any non-auto skill (e.g. Masenko)
            syncSelectedSkillToAuto();

            System.out.println("[BRIDGE] assignAutoSkill id=" + templateId + " (" + getSkillTemplateName(chosenSkill) + ") mode=" + m + " slot=" + (targetIdx + 1));
            return true;
        } catch (Throwable t) {
            lastSkillError = "Lỗi gán chiêu: " + t.getMessage();
            System.out.println("[BRIDGE] assignAutoSkill error: " + t);
            return false;
        }
    }

    private static boolean hasValidAutoSkill() {
        try {
            Class<?> clsJ = getGameClass("nro.j");
            if (clsJ == null) return false;
            Field fAutoA = getTypedField(clsJ, "a", Vector.class);
            if (fAutoA == null) return false;
            Vector autoSkills = (Vector) fAutoA.get(null);
            if (autoSkills == null || autoSkills.isEmpty()) return false;
            for (int i = 0; i < autoSkills.size(); i++) {
                Object skill = autoSkills.elementAt(i);
                if (skill != null && getSkillTemplateId(skill) >= 0) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void ensureAutoSkillConfigured() {
        if (!hasValidAutoSkill()) {
            configurePunchSkill();
        }
    }

    // Keep character's active selected skill (myChar.d) inside the configured Auto Skill list (nro.j.a).
    // Prevents in-game TDLT (nro.ct.cT) from spamming an unassigned skill (like slot 2 Masenko) when only Demon punch is assigned.
    private static void syncSelectedSkillToAuto() {
        try {
            Class<?> clsJ = getGameClass("nro.j");
            Class<?> clsCd = getGameClass("nro.cd");
            Class<?> clsCt = getGameClass("nro.ct");
            Object myChar = getMyChar();
            if (clsJ == null || clsCd == null || myChar == null) return;

            Field fAutoA = getTypedField(clsJ, "a", Vector.class);
            if (fAutoA == null) return;
            Vector autoSkills = (Vector) fAutoA.get(null);
            if (autoSkills == null || autoSkills.isEmpty()) return;

            Object firstAuto = null;
            Field fCharSkill = getTypedFieldByTypeName(clsCd, "d", "nro.ao");
            Object curSkill = (fCharSkill != null) ? fCharSkill.get(myChar) : null;
            int curId = getSkillTemplateId(curSkill);
            boolean curAllowed = false;

            for (int i = 0; i < autoSkills.size(); i++) {
                Object sk = autoSkills.elementAt(i);
                if (sk == null) continue;
                int skId = getSkillTemplateId(sk);
                if (skId < 0) continue;
                if (firstAuto == null) firstAuto = sk;
                if (curId >= 0 && skId == curId) {
                    curAllowed = true;
                }
            }

            if (firstAuto != null && !curAllowed) {
                boolean switched = false;
                if (clsCt != null) {
                    try {
                        Method mInst = getTypedMethodByReturnName(clsCt, "a", true, "nro.ct");
                        Object ctInst = (mInst != null) ? mInst.invoke(null) : null;
                        if (ctInst != null) {
                            Method mSel = getTypedMethod(clsCt, "b", false, void.class, firstAuto.getClass(), boolean.class);
                            if (mSel != null) {
                                mSel.invoke(ctInst, firstAuto, Boolean.TRUE);
                                switched = true;
                            }
                        }
                    } catch (Throwable ignored) {}
                }
                if (fCharSkill != null) {
                    fCharSkill.set(myChar, firstAuto);
                }
                System.out.println("[BRIDGE] Synced selected skill from id=" + curId + " -> " +
                                   getSkillTemplateName(firstAuto) + " (id=" + getSkillTemplateId(firstAuto) +
                                   ", viaCt=" + switched + ")");
            }

            // Always neutralize nro.m cached auto-switch skills (a, c, v) so nro.m.Q/S/O never reverts myChar.d
            // back to an unassigned skill like Chiêu Masenko (id=3)
            try {
                Class<?> clsM = getGameClass("nro.m");
                if (clsM != null) {
                    Field fMv = getTypedField(clsM, "v", boolean.class);
                    if (fMv != null && fMv.getBoolean(null)) fMv.setBoolean(null, false);
                    Field fMa = getTypedFieldByTypeName(clsM, "a", "nro.ao");
                    if (fMa != null && fMa.get(null) != null) fMa.set(null, null);
                    Field fMc = getTypedFieldByTypeName(clsM, "c", "nro.ao");
                    if (fMc != null && fMc.get(null) != null) fMc.set(null, null);
                }
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    // Clear stuck Auto-Pick moving flag (nro.i.m) when bag is full, Auto-Pick is off, or stuck > 4.5s
    // so nro.j.H() (Tàn Sát) is never blocked from attacking or rotating skills.
    private static void clearStuckAutoPick(int bagFree) {
        try {
            Class<?> clsI = getGameClass("nro.i");
            if (clsI == null) return;
            Field fIl = getTypedField(clsI, "l", boolean.class);
            Field fIm = getTypedField(clsI, "m", boolean.class);
            if (fIm == null) return;
            boolean movingToItem = fIm.getBoolean(null);
            boolean autoPickOn = (fIl != null) && fIl.getBoolean(null);
            if (!movingToItem) {
                autoPickStuckSinceMs = 0L;
                return;
            }
            long now = System.currentTimeMillis();
            if (!autoPickOn || bagFree == 0) {
                fIm.setBoolean(null, false);
                autoPickStuckSinceMs = 0L;
                return;
            }
            if (autoPickStuckSinceMs == 0L) {
                autoPickStuckSinceMs = now;
            } else if (now - autoPickStuckSinceMs >= 4500L) {
                fIm.setBoolean(null, false);
                autoPickStuckSinceMs = 0L;
                System.out.println("[WATCHDOG] Cleared stuck Auto-Pick flag (nro.i.m) after 4.5s");
            }
        } catch (Throwable ignored) {}
    }

    // Auto-eat Đậu thần (item type 6) when HP < 35% or KI < 25% during auto-farm
    private static void maybeEatPeaIfNeeded(long hp, long hpMax, long mp, long mpMax) {
        try {
            if (hpMax <= 0) return;
            boolean lowHp = (hp * 100L) / hpMax < 35L;
            boolean lowMp = (mpMax > 0) && ((mp * 100L) / mpMax < 25L);
            if (!lowHp && !lowMp) return;
            long now = System.currentTimeMillis();
            if (now - lastPeaUseMs < 5000L) return;

            Object myChar = getMyChar();
            if (myChar == null) return;
            Field fBag = getTypedFieldByTypeName(myChar.getClass(), "b", "nro.cD[]");
            Object rawBag = (fBag != null) ? fBag.get(myChar) : null;
            if (!(rawBag instanceof Object[])) return;
            Object[] bag = (Object[]) rawBag;
            int peaSlot = -1;
            for (int i = 0; i < bag.length; i++) {
                Object item = bag[i];
                if (item == null) continue;
                Field fTpl = getTypedFieldByTypeName(item.getClass(), "a", "nro.cH");
                Object tpl = (fTpl != null) ? fTpl.get(item) : null;
                if (tpl == null) continue;
                Field fType = getTypedField(tpl.getClass(), "aJ", byte.class);
                if (fType != null && fType.getByte(tpl) == 6) {
                    peaSlot = i;
                    break;
                }
            }
            if (peaSlot >= 0) {
                Class<?> clsX = getGameClass("nro.X");
                if (clsX != null) {
                    Method mUse = getTypedMethod(clsX, "k", true, void.class, int.class);
                    if (mUse != null) {
                        lastPeaUseMs = now;
                        mUse.invoke(null, peaSlot);
                        System.out.println("[WATCHDOG] Auto-used Đậu thần from bag slot " + (peaSlot + 1));
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    // Ultra-conservative trash filter: only plain mob-drop gear (type 0..4), NEVER SKH, upgraded, SPL, locked, timed, or special items.
    private static boolean isSkhItem(Object item) {
        if (item == null) return false;
        try {
            Class<?> clsCD = getGameClass("nro.cD");
            Method isSkhMeth = (clsCD != null) ? getTypedMethod(clsCD, "b", true, boolean.class, clsCD) : null;
            if (isSkhMeth != null && Boolean.TRUE.equals(isSkhMeth.invoke(null, item))) {
                return true;
            }
            Field fOpts = getTypedFieldByTypeName(item.getClass(), "b", "nro.cF[]");
            Object rawOpts = (fOpts != null) ? fOpts.get(item) : null;
            if (rawOpts instanceof Object[]) {
                Object[] opts = (Object[]) rawOpts;
                for (int j = 0; j < opts.length; j++) {
                    Object opt = opts[j];
                    if (opt == null) continue;
                    Field fOptTpl = getTypedFieldByTypeName(opt.getClass(), "a", "nro.cG");
                    Object optTpl = (fOptTpl != null) ? fOptTpl.get(opt) : null;
                    if (optTpl == null) continue;
                    Field fHq = getTypedField(optTpl.getClass(), "hQ", int.class);
                    int optId = (fHq != null) ? fHq.getInt(optTpl) : -1;
                    if (optId >= 127 && optId <= 144) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean hasStarOption(Object item) {
        if (item == null) return false;
        try {
            Field fOpts = getTypedFieldByTypeName(item.getClass(), "b", "nro.cF[]");
            Object rawOpts = (fOpts != null) ? fOpts.get(item) : null;
            if (rawOpts instanceof Object[]) {
                Object[] opts = (Object[]) rawOpts;
                for (int j = 0; j < opts.length; j++) {
                    Object opt = opts[j];
                    if (opt == null) continue;
                    Field fOptTpl = getTypedFieldByTypeName(opt.getClass(), "a", "nro.cG");
                    Object optTpl = (fOptTpl != null) ? fOptTpl.get(opt) : null;
                    if (optTpl == null) continue;
                    Field fHq = getTypedField(optTpl.getClass(), "hQ", int.class);
                    int optId = (fHq != null) ? fHq.getInt(optTpl) : -1;
                    Field fParam = getTypedField(opt.getClass(), "bA", int.class);
                    int param = (fParam != null) ? fParam.getInt(opt) : 0;
                    if (optId == 102 && param > 0) return true;
                    if (optId == 107 && param > 0) return true;
                    Field fOptName = getTypedField(optTpl.getClass(), "b", String.class);
                    String optLower = (fOptName != null && fOptName.get(optTpl) != null)
                        ? String.valueOf(fOptName.get(optTpl)).toLowerCase(Locale.ROOT) : "";
                    if ((optLower.contains("sao pha lê") || optLower.contains("spl")) && param > 0) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // Determine trash action ("drop" or "sell") for an item, or null if protected/not trash.
    // HARD RULE: Never allow selling or dropping Set Kích Hoạt (SKH) or Sao Pha Lê (SPL) items.
    private static String getTrashActionForItem(Object item) {
        if (item == null) return null;
        try {
            if (isSkhItem(item) || hasStarOption(item)) return null;

            Field fTpl = getTypedFieldByTypeName(item.getClass(), "a", "nro.cH");
            Object tpl = (fTpl != null) ? fTpl.get(item) : null;
            if (tpl == null) return null;

            Field fId = getTypedField(tpl.getClass(), "N", short.class);
            int itemId = (fId != null) ? (fId.getShort(tpl) & 0xFFFF) : -1;
            String customAction = getTrashActionById(itemId);
            if (customAction != null) {
                return customAction;
            }

            // Default safe auto-trash rule: plain mob-drop gear (type 0..4), 0 SPL, non-SKH, non-locked, non-upgraded, non-special
            Field fType = getTypedField(tpl.getClass(), "aJ", byte.class);
            int itemType = (fType != null) ? fType.getByte(tpl) : -1;
            if (itemType < 0 || itemType > 4) return null;

            Field fName = getTypedField(tpl.getClass(), "b", String.class);
            String nameLower = (fName != null && fName.get(tpl) != null)
                ? String.valueOf(fName.get(tpl)).toLowerCase(Locale.ROOT) : "";
            String[] keepWords = new String[]{
                "vip", "noel", "tết", "tet", "thần", "than", "hủy diệt", "huy diet",
                "cải trang", "cai trang", "pet", "vệ tinh", "ngọc", "đậu", "capsule",
                "tự động", "bông tai", "giáp tập", "lưỡng long", "đại thiên"
            };
            for (int i = 0; i < keepWords.length; i++) {
                if (nameLower.contains(keepWords[i])) return null;
            }

            Field fOpts = getTypedFieldByTypeName(item.getClass(), "b", "nro.cF[]");
            Object rawOpts = (fOpts != null) ? fOpts.get(item) : null;
            if (rawOpts instanceof Object[]) {
                Object[] opts = (Object[]) rawOpts;
                for (int j = 0; j < opts.length; j++) {
                    Object opt = opts[j];
                    if (opt == null) continue;
                    Field fOptTpl = getTypedFieldByTypeName(opt.getClass(), "a", "nro.cG");
                    Object optTpl = (fOptTpl != null) ? fOptTpl.get(opt) : null;
                    if (optTpl == null) continue;
                    Field fHq = getTypedField(optTpl.getClass(), "hQ", int.class);
                    int optId = (fHq != null) ? fHq.getInt(optTpl) : -1;
                    // Protect untradeable (30), upgraded (72), timed (93)
                    if (optId == 30 || optId == 72 || optId == 93) return null;
                    Field fOptName = getTypedField(optTpl.getClass(), "b", String.class);
                    String optLower = (fOptName != null && fOptName.get(optTpl) != null)
                        ? String.valueOf(fOptName.get(optTpl)).toLowerCase(Locale.ROOT) : "";
                    if (optLower.contains("không giao dịch") || optLower.contains("hạn sử dụng") ||
                        optLower.contains("kích hoạt") || optLower.contains("cấp độ")) {
                        return null;
                    }
                }
            }
            // Default to on-map drop (cmd -43, verified live) so plain 0-SPL non-SKH mob-drop gear is cleaned
            // automatically with zero trips to town and zero manual rule setup after redeploys.
            return "drop";
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isTrashGearSafeToSell(Object item) {
        return getTrashActionForItem(item) != null;
    }

    private static List<Integer> findTrashSlotsInBag() {
        List<Integer> slots = new ArrayList<Integer>();
        try {
            Object myChar = getMyChar();
            if (myChar == null) return slots;
            Field fBag = getTypedFieldByTypeName(myChar.getClass(), "b", "nro.cD[]");
            Object rawBag = (fBag != null) ? fBag.get(myChar) : null;
            if (!(rawBag instanceof Object[])) return slots;
            Object[] bag = (Object[]) rawBag;
            for (int i = 0; i < bag.length; i++) {
                if (bag[i] != null && getTrashActionForItem(bag[i]) != null) {
                    slots.add(Integer.valueOf(i));
                }
            }
        } catch (Throwable ignored) {}
        return slots;
    }

    private static List<Integer> findTrashSlotsByAction(String targetAction) {
        List<Integer> slots = new ArrayList<Integer>();
        try {
            Object myChar = getMyChar();
            if (myChar == null) return slots;
            Field fBag = getTypedFieldByTypeName(myChar.getClass(), "b", "nro.cD[]");
            Object rawBag = (fBag != null) ? fBag.get(myChar) : null;
            if (!(rawBag instanceof Object[])) return slots;
            Object[] bag = (Object[]) rawBag;
            for (int i = 0; i < bag.length; i++) {
                if (bag[i] != null && targetAction.equals(getTrashActionForItem(bag[i]))) {
                    slots.add(Integer.valueOf(i));
                }
            }
        } catch (Throwable ignored) {}
        return slots;
    }

    public static synchronized boolean startCleanBagWorker(final boolean manual) {
        if (claimingFreeCharm && (System.currentTimeMillis() - claimingFreeCharmSinceMs < 95000L)) {
            lastCleanStatus = "Đang đi nhận bùa miễn phí, tạm chờ dọn đồ...";
            return true;
        }
        if (cleaningBag && (System.currentTimeMillis() - cleaningBagSinceMs < 75000L)) {
            lastCleanStatus = "Đang xử lý dọn đồ / chuyển rương...";
            return true;
        }
        final List<Integer> initialDrop = findTrashSlotsByAction("drop");
        final List<Integer> initialSell = findTrashSlotsByAction("sell");
        if (initialDrop.isEmpty() && initialSell.isEmpty()) {
            lastCleanStatus = "Không có vật phẩm rác hợp lệ (không phải SKH / SPL) để dọn.";
            return false;
        }
        cleaningBag = true;
        cleaningBagSinceMs = System.currentTimeMillis();
        lastCleanAttemptMs = cleaningBagSinceMs;
        lastPeriodicCleanMs = cleaningBagSinceMs;
        lastCleanStatus = "Đang dọn: " + initialDrop.size() + " vứt tại map, " + initialSell.size() + " bán tại làng...";

        Thread t = new Thread(new Runnable() {
            public void run() {
                int dropped = 0;
                int sold = 0;
                int returnMap = -1;
                int origMap = -1;
                try {
                    Object myChar = getMyChar();
                    if (myChar == null) {
                        lastCleanStatus = "Chưa vào game.";
                        return;
                    }
                    int gender = 0;
                    Field fGender = getTypedField(myChar.getClass(), "hH", int.class);
                    if (fGender != null) {
                        int g = fGender.getInt(myChar);
                        if (g >= 0 && g <= 2) gender = g;
                    }
                    int homeMap = gender * 7;

                    Class<?> clsAv = getGameClass("nro.av");
                    Field fH = (clsAv != null) ? getTypedField(clsAv, "h", int.class) : null;
                    origMap = (fH != null) ? fH.getInt(null) : -1;
                    returnMap = (autoFarmMap >= 0) ? autoFarmMap : origMap;

                    Class<?> clsAm = getGameClass("nro.am");
                    Method mAmA = (clsAm != null) ? getTypedMethodByReturnName(clsAm, "a", true, "nro.am") : null;
                    Object amInst = (mAmA != null) ? mAmA.invoke(null) : null;
                    if (amInst == null) {
                        lastCleanStatus = "Không tìm thấy nro.am để gửi lệnh dọn đồ.";
                        lastDropFailMs = System.currentTimeMillis();
                        lastSellFailMs = System.currentTimeMillis();
                        return;
                    }

                    Field fBag = getTypedFieldByTypeName(myChar.getClass(), "b", "nro.cD[]");
                    Object rawBag = (fBag != null) ? fBag.get(myChar) : null;
                    if (!(rawBag instanceof Object[])) return;
                    Object[] bag = (Object[]) rawBag;

                    boolean anyDropFailed = false;
                    String dropDiag = "";
                    List<Integer> fallbackSellSlots = new ArrayList<Integer>();
                    // Step 1: Drop items marked "drop" RIGHT AT the current map (NO trip back to Home village!)
                    List<Integer> dropNow = findTrashSlotsByAction("drop");
                    if (!dropNow.isEmpty()) {
                        Method mDrop = getTypedMethod(clsAm, "a", false, void.class, byte.class, byte.class, byte.class, short.class);
                        if (mDrop != null) {
                            for (int i = dropNow.size() - 1; i >= 0 && running; i--) {
                                rawBag = fBag.get(myChar);
                                if (rawBag instanceof Object[]) bag = (Object[]) rawBag;
                                int slot = dropNow.get(i).intValue();
                                if (slot < 0 || slot >= bag.length) continue;
                                Object itemBefore = bag[slot];
                                if (itemBefore == null || !"drop".equals(getTrashActionForItem(itemBefore))) continue;
                                int tplId = -1, itemType = -1;
                                try {
                                    Field fTpl = getTypedFieldByTypeName(itemBefore.getClass(), "a", "nro.cH");
                                    Object tpl = (fTpl != null) ? fTpl.get(itemBefore) : null;
                                    if (tpl != null) {
                                        Field fId = getTypedField(tpl.getClass(), "N", short.class);
                                        if (fId != null) tplId = fId.getShort(tpl) & 0xFFFF;
                                        Field fType = getTypedField(tpl.getClass(), "aJ", byte.class);
                                        if (fType != null) itemType = fType.getByte(tpl);
                                    }
                                } catch (Throwable ignored) {}

                                mDrop.invoke(amInst, Byte.valueOf((byte) 1), Byte.valueOf((byte) 1), Byte.valueOf((byte) slot), Short.valueOf((short) -1));
                                // Wait comfortably past live RTT (~250-350ms) so server finishes queuing the drop confirmation before action=2
                                Thread.sleep(750);
                                mDrop.invoke(amInst, Byte.valueOf((byte) 2), Byte.valueOf((byte) 1), Byte.valueOf((byte) slot), Short.valueOf((short) -1));
                                boolean confirmed = false;
                                long deadline = System.currentTimeMillis() + 2000L;
                                while (System.currentTimeMillis() < deadline) {
                                    Thread.sleep(200);
                                    rawBag = fBag.get(myChar);
                                    if (rawBag instanceof Object[]) {
                                        Object[] curBag = (Object[]) rawBag;
                                        if (slot >= curBag.length || curBag[slot] != itemBefore) {
                                            confirmed = true;
                                            bag = curBag;
                                            break;
                                        }
                                    }
                                }
                                if (!confirmed) {
                                    // Retry once using actual item templateId for equippable gear (type 0..4) if server ignored template=-1
                                    if (itemType >= 0 && itemType <= 4 && tplId >= 0) {
                                        mDrop.invoke(amInst, Byte.valueOf((byte) 1), Byte.valueOf((byte) 1), Byte.valueOf((byte) slot), Short.valueOf((short) tplId));
                                        Thread.sleep(750);
                                        mDrop.invoke(amInst, Byte.valueOf((byte) 2), Byte.valueOf((byte) 1), Byte.valueOf((byte) slot), Short.valueOf((short) tplId));
                                        long retryDeadline = System.currentTimeMillis() + 1800L;
                                        while (System.currentTimeMillis() < retryDeadline) {
                                            Thread.sleep(200);
                                            rawBag = fBag.get(myChar);
                                            if (rawBag instanceof Object[]) {
                                                Object[] curBag = (Object[]) rawBag;
                                                if (slot >= curBag.length || curBag[slot] != itemBefore) {
                                                    confirmed = true;
                                                    bag = curBag;
                                                    break;
                                                }
                                            }
                                        }
                                    }
                                }
                                if (confirmed) {
                                    dropped++;
                                    bagCleanedCount++;
                                    Thread.sleep(1050); // Respect server drop cooldown between multiple drops
                                } else {
                                    // Plain non-SKH 0-SPL gear that could not be dropped on-map falls back to village selling
                                    if (itemType >= 0 && itemType <= 4 && !isSkhItem(itemBefore) && !hasStarOption(itemBefore)) {
                                        fallbackSellSlots.add(Integer.valueOf(slot));
                                        System.out.println("[CLEAN_BAG] Drop failed for plain gear slot " + (slot + 1) + " (id=" + tplId + "); queuing village sell fallback.");
                                    } else {
                                        anyDropFailed = true;
                                        dropDiag = "drop_fail:slot=" + slot + ",id=" + tplId + ",type=" + itemType;
                                        System.out.println("[CLEAN_BAG] Server did not drop bag slot " + (slot + 1) + " on map " + origMap + " (" + dropDiag + ")");
                                        break;
                                    }
                                }
                            }
                        } else {
                            anyDropFailed = true;
                            dropDiag = "mDrop=null";
                        }
                    }

                    // Step 2: Sell items marked "sell" at Home village (only travel home if sellSlots is non-empty and not in auto-clean backoff!)
                    boolean anySellFailed = false;
                    boolean traveledHome = false;
                    boolean skippedSellBackoff = false;
                    String sellDiag = "";
                    List<Integer> sellNow = findTrashSlotsByAction("sell");
                    // Merge plain mob-drop gear slots that failed on-map drop into village sell fallback
                    for (int fi = 0; fi < fallbackSellSlots.size(); fi++) {
                        Integer fSlot = fallbackSellSlots.get(fi);
                        if (!sellNow.contains(fSlot)) {
                            sellNow.add(fSlot);
                        }
                    }
                    Collections.sort(sellNow);
                    final Set<Integer> fallbackSellSet = new HashSet<Integer>(fallbackSellSlots);
                    if (!manual && !sellNow.isEmpty() && lastSellFailMs > 0L && (System.currentTimeMillis() - lastSellFailMs < 300000L)) {
                        skippedSellBackoff = true;
                        sellNow = new ArrayList<Integer>();
                    }
                    if (!sellNow.isEmpty()) {
                        int curMap = (fH != null) ? fH.getInt(null) : -1;
                        if (curMap != homeMap) {
                            traveledHome = true;
                            pauseAutoForTravel(homeMap);
                            lastCleanStatus = "Đang về làng (Map " + homeMap + ") để bán " + sellNow.size() + " món rác...";
                            travelToMap(homeMap);
                            long deadline = System.currentTimeMillis() + 18000L;
                            while (running && System.currentTimeMillis() < deadline) {
                                Thread.sleep(600);
                                curMap = (fH != null) ? fH.getInt(null) : -1;
                                if (curMap == homeMap) break;
                            }
                        }
                        if (curMap == homeMap) {
                            Thread.sleep(traveledHome ? 1500 : 500);
                            int shopNpcId = 7 + gender;
                            int openedNpcId = -1;
                            int npcCount = 0;
                            try {
                                Class<?> clsCt = getGameClass("nro.ct");
                                Class<?> clsF = getGameClass("nro.F");
                                Field fNpcs = (clsCt != null) ? getTypedFieldByTypeName(clsCt, "aa", "nro.cS") : null;
                                Vector npcs = (fNpcs != null) ? (Vector) fNpcs.get(null) : null;
                                Method mTp = (clsF != null) ? getTypedMethod(clsF, "a", true, void.class, int.class, int.class) : null;
                                if (npcs != null) {
                                    npcCount = npcs.size();
                                    int tx = -1, ty = -1;
                                    for (int ni = 0; ni < npcs.size(); ni++) {
                                        Object npc = npcs.elementAt(ni);
                                        if (npc == null) continue;
                                        Field fNpcTpl = getTypedFieldByTypeName(npc.getClass(), "a", "nro.cW");
                                        Object npcTpl = (fNpcTpl != null) ? fNpcTpl.get(npc) : null;
                                        Field fId = (npcTpl != null) ? getTypedField(npcTpl.getClass(), "bA", int.class) : null;
                                        int nid = (fId != null) ? fId.getInt(npcTpl) : -1;
                                        if (nid == shopNpcId || nid == 7 || nid == 8 || nid == 9) {
                                            Field fX = getTypedField(npc.getClass(), "gv", int.class);
                                            Field fY = getTypedField(npc.getClass(), "gA", int.class);
                                            if (fX != null && fY != null) {
                                                tx = fX.getInt(npc);
                                                ty = fY.getInt(npc);
                                                openedNpcId = nid;
                                                if (nid == shopNpcId) break;
                                            }
                                        }
                                    }
                                    if (tx >= 0 && ty >= 0 && mTp != null) {
                                        mTp.invoke(null, Integer.valueOf(tx), Integer.valueOf(ty));
                                        Thread.sleep(500);
                                    }
                                }
                            } catch (Throwable ignored) {}

                            // Dismiss any stray update dialog before talking to village shop NPC
                            try { maybeAutoDismissUpdateDialog(); } catch (Throwable ignored) {}

                            // Open village shop NPC menu (cmd 33: nro.am.Q(npcId)), read the actual menu labels from nro.cr.a (nro.cL.t),
                            // and confirm the exact "Cửa hàng" option (cmd 32: nro.am.a(short, byte)) instead of blindly assuming index 0.
                            boolean sentOpen = false;
                            boolean sentConfirm = false;
                            int shopMenuIdx = 0;
                            String menuDiag = "";
                            if (openedNpcId >= 0) {
                                try {
                                    Method mOpenNpc = getTypedMethod(clsAm, "Q", false, void.class, int.class);
                                    if (mOpenNpc != null) {
                                        mOpenNpc.invoke(amInst, Integer.valueOf(openedNpcId));
                                        sentOpen = true;
                                        Thread.sleep(900);
                                    }
                                } catch (Throwable ignored) {}
                                try {
                                    Class<?> clsCr = getGameClass("nro.cr");
                                    Field fMenu = (clsCr != null) ? getTypedFieldByTypeName(clsCr, "a", "nro.cL") : null;
                                    Object menuObj = (fMenu != null) ? fMenu.get(null) : null;
                                    if (menuObj != null) {
                                        Field fVec = getTypedFieldByTypeName(menuObj.getClass(), "t", "nro.cS");
                                        Object rawVec = (fVec != null) ? fVec.get(menuObj) : null;
                                        if (rawVec instanceof Vector) {
                                            Vector mv = (Vector) rawVec;
                                            StringBuilder msb = new StringBuilder();
                                            int foundIdx = -1;
                                            for (int mi = 0; mi < mv.size(); mi++) {
                                                Object cmdObj = mv.elementAt(mi);
                                                if (cmdObj == null) continue;
                                                String lbl = "";
                                                Field fLbl = getTypedField(cmdObj.getClass(), "a", String.class);
                                                if (fLbl != null && fLbl.get(cmdObj) != null) {
                                                    lbl = String.valueOf(fLbl.get(cmdObj));
                                                } else {
                                                    Field fLbl2 = getTypedField(cmdObj.getClass(), "J", String.class);
                                                    if (fLbl2 != null && fLbl2.get(cmdObj) != null) lbl = String.valueOf(fLbl2.get(cmdObj));
                                                }
                                                if (msb.length() > 0) msb.append("|");
                                                msb.append(mi).append(":").append(lbl.replace('\n', ' ').trim());
                                                String lowLbl = lbl.toLowerCase(Locale.ROOT);
                                                if (foundIdx < 0 && (lowLbl.contains("cửa hàng") || lowLbl.contains("cua hang") || lowLbl.contains("mua bán") || lowLbl.contains("shop"))) {
                                                    foundIdx = mi;
                                                }
                                            }
                                            menuDiag = msb.toString();
                                            if (foundIdx >= 0) shopMenuIdx = foundIdx;
                                        }
                                    }
                                } catch (Throwable ignored) {}
                                try {
                                    Method mConfirmMenu = getTypedMethod(clsAm, "a", false, void.class, short.class, byte.class);
                                    if (mConfirmMenu != null) {
                                        mConfirmMenu.invoke(amInst, Short.valueOf((short) openedNpcId), Byte.valueOf((byte) shopMenuIdx));
                                        sentConfirm = true;
                                        Thread.sleep(1000);
                                    }
                                } catch (Throwable ignored) {}
                            }

                            Method mSell = getTypedMethod(clsAm, "a", false, void.class, byte.class, byte.class, short.class);
                            sellDiag = "map=" + curMap + ",npc=" + openedNpcId + "/" + npcCount + ",open=" + sentOpen + ",confirm=" + sentConfirm + "@" + shopMenuIdx + ",menu=[" + menuDiag + "],mSell=" + (mSell != null);
                            if (mSell != null) {
                                // Refresh sell list while preserving plain-gear fallback slots that failed on-map drop
                                List<Integer> refreshedSell = findTrashSlotsByAction("sell");
                                for (Integer fs : fallbackSellSet) {
                                    if (!refreshedSell.contains(fs)) refreshedSell.add(fs);
                                }
                                Collections.sort(refreshedSell);
                                sellNow = refreshedSell;
                                for (int i = sellNow.size() - 1; i >= 0 && running; i--) {
                                    int slot = sellNow.get(i).intValue();
                                    rawBag = fBag.get(myChar);
                                    if (rawBag instanceof Object[]) bag = (Object[]) rawBag;
                                    if (slot < 0 || slot >= bag.length) continue;
                                    Object itemBefore = bag[slot];
                                    if (itemBefore == null || isSkhItem(itemBefore) || hasStarOption(itemBefore)) continue;
                                    boolean isFallback = fallbackSellSet.contains(Integer.valueOf(slot));
                                    if (!isFallback && !"sell".equals(getTrashActionForItem(itemBefore))) continue;
                                    mSell.invoke(amInst, Byte.valueOf((byte) 0), Byte.valueOf((byte) 1), Short.valueOf((short) slot));
                                    // Wait for server's ask-sell dialog response (RTT can be 250-500ms) before sending confirm (action=1)
                                    String askDlgTxt = "";
                                    long askDeadline = System.currentTimeMillis() + 1400L;
                                    try {
                                        Class<?> clsCrDlg = getGameClass("nro.cr");
                                        while (System.currentTimeMillis() < askDeadline) {
                                            Thread.sleep(150);
                                            if (clsCrDlg != null) {
                                                Field fE = getTypedFieldByTypeName(clsCrDlg, "e", "nro.cR");
                                                Object dObj = (fE != null) ? fE.get(null) : null;
                                                if (dObj == null) {
                                                    Field fAp = getTypedFieldByTypeName(clsCrDlg, "a", "nro.aP");
                                                    dObj = (fAp != null) ? fAp.get(null) : null;
                                                }
                                                if (dObj != null) {
                                                    String t = extractDialogText(dObj);
                                                    if (!t.isEmpty()) {
                                                        askDlgTxt = t;
                                                        break;
                                                    }
                                                }
                                            }
                                        }
                                    } catch (Throwable ignored) {}
                                    mSell.invoke(amInst, Byte.valueOf((byte) 1), Byte.valueOf((byte) 1), Short.valueOf((short) slot));
                                    boolean confirmed = false;
                                    long confirmDeadline = System.currentTimeMillis() + 2000L;
                                    while (System.currentTimeMillis() < confirmDeadline) {
                                        Thread.sleep(200);
                                        rawBag = fBag.get(myChar);
                                        if (rawBag instanceof Object[]) {
                                            Object[] curBag = (Object[]) rawBag;
                                            if (slot >= curBag.length || curBag[slot] != itemBefore) {
                                                confirmed = true;
                                                bag = curBag;
                                                break;
                                            }
                                        }
                                    }
                                    if (confirmed) {
                                        sold++;
                                        bagCleanedCount++;
                                        Thread.sleep(700);
                                    } else {
                                        anySellFailed = true;
                                        sellDiag += ",slot=" + slot + "_rejected,dlg=[" + askDlgTxt + "]";
                                        break;
                                    }
                                }
                            } else {
                                anySellFailed = true;
                            }
                            try { dismissDialog(); } catch (Throwable ignored) {}
                        } else {
                            anySellFailed = true;
                            sellDiag = "map=" + curMap + "!=home=" + homeMap;
                        }
                        if (anySellFailed && !sellDiag.isEmpty()) {
                            System.out.println("[CLEAN_BAG] Sell failed: " + sellDiag);
                        }
                    }

                    long nowDone = System.currentTimeMillis();
                    if (anyDropFailed) {
                        lastDropFailMs = nowDone;
                    } else if (dropped > 0) {
                        lastDropFailMs = 0L;
                    }
                    if (anySellFailed) {
                        lastSellFailMs = nowDone;
                    } else if (sold > 0) {
                        lastSellFailMs = 0L;
                    }

                    String failDetails = "";
                    if (anyDropFailed && !dropDiag.isEmpty()) failDetails += " [" + dropDiag + "]";
                    if (anySellFailed && !sellDiag.isEmpty()) failDetails += " [" + sellDiag + "]";

                    boolean anyFailed = anyDropFailed || anySellFailed;
                    if (anyFailed && dropped == 0 && sold == 0) {
                        lastCleanStatus = "Chưa vứt/bán được đồ rác (bước lỗi tạm chờ thử lại)." + failDetails;
                    } else if (anyFailed) {
                        lastCleanStatus = "Đã vứt " + dropped + " / bán " + sold + " món" + (anySellFailed ? " (bán lỗi, vẫn tiếp tục tự vứt tại map)" : " (vứt lỗi, tạm chờ 60s)") + failDetails;
                    } else if (skippedSellBackoff) {
                        lastCleanStatus = "Đã vứt " + dropped + " món tại map (tạm bỏ qua bán tại làng do đang chờ 5 phút).";
                    } else {
                        lastCleanStatus = "Đã dọn: vứt " + dropped + " tại map, bán " + sold + " tại làng.";
                    }
                    System.out.println("[CLEAN_BAG] dropped=" + dropped + " sold=" + sold + " (manual=" + manual + ", anyFailed=" + anyFailed + ")");

                    // Goback immediately if we traveled home while autoFarmActive is off
                    if (traveledHome && !autoFarmActive && returnMap >= 0) {
                        int nowMap = (fH != null) ? fH.getInt(null) : -1;
                        if (nowMap != returnMap) travelToMap(returnMap);
                    }
                } catch (Throwable ex) {
                    lastCleanStatus = "Lỗi dọn rương: " + ex.getMessage();
                    System.out.println("[CLEAN_BAG] error: " + ex);
                } finally {
                    cleaningBag = false;
                    cleaningBagSinceMs = 0L;
                    lastWatchdogTravelMs = 0L;
                }
            }
        }, "NRO-CleanBag-Worker");
        t.setDaemon(true);
        cleanBagThread = t;
        t.start();
        return true;
    }

    // Move an item between bag and chest (direction: "to_box" or "from_box").
    // Flies to House (21 + gender), locates & opens chest NPC (handling direct -35 or menu cmd 32),
    // re-reads source/destination arrays after chest refresh, sends nro.am.d(type, slot),
    // verifies real qty/slot transfer (avoiding false positives from array replacement), then returns.
    public static synchronized boolean startBoxTransferWorker(final String direction, final int slot1Based, final int templateId) {
        lastBoxTransferError = "";
        final boolean toBox = "to_box".equalsIgnoreCase(direction) || "bag_to_box".equalsIgnoreCase(direction);
        final boolean fromBox = "from_box".equalsIgnoreCase(direction) || "box_to_bag".equalsIgnoreCase(direction);
        if (!toBox && !fromBox) {
            lastBoxTransferError = "Hướng chuyển không hợp lệ (chỉ hỗ trợ to_box / from_box).";
            return false;
        }
        if (slot1Based < 1 || slot1Based > 128) {
            lastBoxTransferError = "Vị trí ô không hợp lệ (hỗ trợ ô 1..128).";
            return false;
        }
        if (buyingTdlt || claimingFreeCharm) {
            lastBoxTransferError = buyingTdlt
                ? "Đang bận mua TDLT, vui lòng chờ vài giây."
                : "Đang đi nhận bùa miễn phí, vui lòng chờ vài giây.";
            return false;
        }
        if (cleaningBag && (System.currentTimeMillis() - cleaningBagSinceMs < 75000L)) {
            lastBoxTransferError = "Đang xử lý dọn đồ hoặc chuyển rương khác, vui lòng chờ vài giây.";
            return false;
        }
        if (!isMidletLoaded()) {
            lastBoxTransferError = "Chưa vào game.";
            return false;
        }
        Object initChar = getMyChar();
        if (initChar == null) {
            lastBoxTransferError = "Chưa vào game.";
            return false;
        }
        final int initSlot0;
        final int initTid;
        final int initQty;
        final int initType;
        final String initName;
        try {
            Field fInitSrc = getTypedFieldByTypeName(initChar.getClass(), toBox ? "b" : "c", "nro.cD[]");
            Field fInitDst = getTypedFieldByTypeName(initChar.getClass(), toBox ? "c" : "b", "nro.cD[]");
            Object rawInitSrc = (fInitSrc != null) ? fInitSrc.get(initChar) : null;
            Object rawInitDst = (fInitDst != null) ? fInitDst.get(initChar) : null;
            if (!(rawInitSrc instanceof Object[])) {
                lastBoxTransferError = toBox ? "Chưa đọc được hành trang." : "Chưa đồng bộ rương đồ.";
                return false;
            }
            Object[] initSrc = (Object[]) rawInitSrc;
            Object[] initDst = (rawInitDst instanceof Object[]) ? (Object[]) rawInitDst : null;
            int foundSlot = findItemSlot(initSrc, slot1Based - 1, templateId, -1);
            if (foundSlot < 0) {
                lastBoxTransferError = toBox ? "Không tìm thấy vật phẩm trong hành trang." : "Không tìm thấy vật phẩm trong rương đồ.";
                return false;
            }
            if (foundSlot > 127) {
                lastBoxTransferError = "Vị trí ô vượt giới hạn giao thức (128).";
                return false;
            }
            Object initItem = initSrc[foundSlot];
            initSlot0 = foundSlot;
            initTid = (templateId >= 0) ? templateId : getItemTemplateIdSafe(initItem);
            initQty = getItemQtySafe(initItem);
            initType = getItemTypeSafe(initItem);
            initName = getItemNameSafe(initItem);
            if (fromBox && initDst != null && countFreeSlots(initDst) == 0 && !canStackIntoDestination(initDst, initTid, initType, initQty)) {
                lastBoxTransferError = "Hành trang đã đầy, hãy dọn bớt ô trống trước khi lấy " + initName + " từ rương.";
                return false;
            }
            if (toBox && initDst != null && initDst.length > 0 && countFreeSlots(initDst) == 0 && !canStackIntoDestination(initDst, initTid, initType, initQty)) {
                lastBoxTransferError = "Rương đồ đã đầy, không thể cất thêm " + initName + ".";
                return false;
            }
        } catch (Throwable ex) {
            lastBoxTransferError = "Lỗi đọc dữ liệu túi/rương: " + ex.getMessage();
            return false;
        }

        cleaningBag = true;
        cleaningBagSinceMs = System.currentTimeMillis();
        lastCleanStatus = toBox ? ("Đang chuẩn bị cất " + initName + " vào rương...") : ("Đang chuẩn bị lấy " + initName + " từ rương...");

        Thread t = new Thread(new Runnable() {
            public void run() {
                int returnMap = -1;
                int returnZone = -1;
                try {
                    Object myChar = getMyChar();
                    if (myChar == null) return;
                    int gender = 0;
                    Field fGender = getTypedField(myChar.getClass(), "hH", int.class);
                    if (fGender != null) {
                        int g = fGender.getInt(myChar);
                        if (g >= 0 && g <= 2) gender = g;
                    }
                    int houseMap = 21 + gender; // 21: Nhà Gôhan, 22: Nhà Moori, 23: Nhà Broly

                    Class<?> clsAv = getGameClass("nro.av");
                    Field fH = (clsAv != null) ? getTypedField(clsAv, "h", int.class) : null;
                    Field fJ = (clsAv != null) ? getTypedField(clsAv, "j", int.class) : null;
                    int origMap = (fH != null) ? fH.getInt(null) : -1;
                    int origZone = (fJ != null) ? fJ.getInt(null) : -1;
                    returnMap = (autoFarmMap >= 0) ? autoFarmMap : origMap;
                    returnZone = (autoFarmZone >= 0) ? autoFarmZone : origZone;

                    Field fSrc = getTypedFieldByTypeName(myChar.getClass(), toBox ? "b" : "c", "nro.cD[]");
                    Field fDst = getTypedFieldByTypeName(myChar.getClass(), toBox ? "c" : "b", "nro.cD[]");
                    if (fSrc == null || fDst == null) {
                        lastCleanStatus = "Không đọc được cấu trúc hành trang/rương đồ.";
                        return;
                    }

                    pauseAutoForTravel(houseMap);
                    int curMap = (fH != null) ? fH.getInt(null) : -1;
                    boolean traveledToHouse = false;
                    if (curMap != houseMap) {
                        traveledToHouse = true;
                        lastCleanStatus = "Đang về nhà (Map " + houseMap + ") để " + (toBox ? "cất " : "lấy ") + initName + "...";
                        boolean startedTravel = travelToMap(houseMap);
                        if (!startedTravel) {
                            lastCleanStatus = "Chưa kích hoạt được Xmap về nhà (Map " + houseMap + ").";
                            return;
                        }
                        long deadline = System.currentTimeMillis() + 30000L;
                        boolean retriedTravel = false;
                        while (running && System.currentTimeMillis() < deadline) {
                            Thread.sleep(600);
                            checkAndUnstickXmap();
                            curMap = (fH != null) ? fH.getInt(null) : -1;
                            if (curMap == houseMap) break;
                            Class<?> cls_f = getGameClass("nro.f");
                            Field fE = (cls_f != null) ? getTypedField(cls_f, "e", boolean.class) : null;
                            if (!retriedTravel && fE != null && !fE.getBoolean(null)) {
                                retriedTravel = true;
                                travelToMap(houseMap);
                            }
                        }
                    }
                    if (curMap != houseMap) {
                        lastCleanStatus = "Chưa về được nhà (Map " + houseMap + ", đang ở Map " + curMap + ").";
                        return;
                    }
                    // Stop Xmap immediately and let house map entry settle (TeaMobi rejects GET_ITEM/cmd -40 during transition)
                    stopXmap();
                    pauseAutoForTravel(houseMap);
                    if (traveledToHouse) {
                        Thread.sleep(3000L);
                    } else {
                        Thread.sleep(500L);
                    }

                    // Wait for chest NPC inside house map (prefer name containing "rương"/"ruong", then templateId == 3)
                    int chestNpcId = -1;
                    String chestNpcName = "";
                    Object chestNpcObj = null;
                    int npcX = -1, npcY = -1;
                    Class<?> clsCt = getGameClass("nro.ct");
                    Class<?> clsF = getGameClass("nro.F");
                    Field fNpcs = (clsCt != null) ? getTypedFieldByTypeName(clsCt, "aa", "nro.cS") : null;
                    long npcDeadline = System.currentTimeMillis() + (traveledToHouse ? 3500L : 800L);
                    while (running) {
                        try {
                            Vector npcs = (fNpcs != null) ? (Vector) fNpcs.get(null) : null;
                            if (npcs != null && npcs.size() > 0) {
                                int fbId = -1, fbX = -1, fbY = -1;
                                String fbName = "";
                                Object fbObj = null;
                                int id3Id = -1, id3X = -1, id3Y = -1;
                                String id3Name = "";
                                Object id3Obj = null;
                                for (int ni = 0; ni < npcs.size(); ni++) {
                                    Object npc = npcs.elementAt(ni);
                                    if (npc == null) continue;
                                    Field fNpcTpl = getTypedFieldByTypeName(npc.getClass(), "a", "nro.cW");
                                    Object npcTpl = (fNpcTpl != null) ? fNpcTpl.get(npc) : null;
                                    Field fId = (npcTpl != null) ? getTypedField(npcTpl.getClass(), "bA", int.class) : null;
                                    Field fNm = (npcTpl != null) ? getTypedField(npcTpl.getClass(), "a", String.class) : null;
                                    int nid = (fId != null) ? fId.getInt(npcTpl) : -1;
                                    String nm = (fNm != null && fNm.get(npcTpl) != null) ? String.valueOf(fNm.get(npcTpl)) : "";
                                    Field fX = getTypedField(npc.getClass(), "gv", int.class);
                                    Field fY = getTypedField(npc.getClass(), "gA", int.class);
                                    if (fX == null || fY == null) continue;
                                    int nx = fX.getInt(npc);
                                    int ny = fY.getInt(npc);
                                    if (fbObj == null) {
                                        fbObj = npc; fbId = nid; fbX = nx; fbY = ny; fbName = nm;
                                    }
                                    String lowNm = nm.toLowerCase(Locale.ROOT);
                                    if (lowNm.contains("rương") || lowNm.contains("ruong")) {
                                        chestNpcObj = npc; chestNpcId = nid; npcX = nx; npcY = ny; chestNpcName = nm;
                                        break;
                                    }
                                    if (nid == 3 && id3Obj == null) {
                                        id3Obj = npc; id3Id = nid; id3X = nx; id3Y = ny; id3Name = nm;
                                    }
                                }
                                if (chestNpcObj == null && id3Obj != null) {
                                    chestNpcObj = id3Obj; chestNpcId = id3Id; npcX = id3X; npcY = id3Y; chestNpcName = id3Name;
                                }
                                if (chestNpcObj == null && fbObj != null && System.currentTimeMillis() >= npcDeadline) {
                                    chestNpcObj = fbObj; chestNpcId = fbId; npcX = fbX; npcY = fbY; chestNpcName = fbName;
                                }
                                if (chestNpcObj != null) break;
                            }
                        } catch (Throwable ignored) {}
                        if (System.currentTimeMillis() >= npcDeadline) break;
                        Thread.sleep(200);
                    }
                    if (chestNpcObj != null) {
                        try {
                            Field fNpcFocus = getTypedFieldByTypeName(myChar.getClass(), "c", "nro.cV");
                            if (fNpcFocus != null) fNpcFocus.set(myChar, chestNpcObj);
                        } catch (Throwable ignored) {}
                        try {
                            Method mTp = (clsF != null) ? getTypedMethod(clsF, "a", true, void.class, int.class, int.class) : null;
                            if (mTp != null && npcX >= 0 && npcY >= 0) {
                                mTp.invoke(null, Integer.valueOf(npcX), Integer.valueOf(npcY));
                                Thread.sleep(450);
                            }
                        } catch (Throwable ignored) {}
                    }

                    // nro.am.Q(npcId) -> cmd 33 (open chest NPC session first)
                    // nro.am.a(short, byte) -> cmd 32 (confirm NPC menu only if server opened nro.cL)
                    // nro.am.d(byte type, byte id) -> cmd -40 (GET_ITEM): 1 = BAG->BOX, 0 = BOX->BAG
                    Class<?> clsAm = getGameClass("nro.am");
                    Method mAmA = (clsAm != null) ? getTypedMethodByReturnName(clsAm, "a", true, "nro.am") : null;
                    Object amInst = (mAmA != null) ? mAmA.invoke(null) : null;
                    Method mGetItem = (clsAm != null) ? getTypedMethod(clsAm, "d", false, void.class, byte.class, byte.class) : null;
                    Method mOpenNpc = (clsAm != null) ? getTypedMethod(clsAm, "Q", false, void.class, int.class) : null;
                    Method mConfirmMenu = (clsAm != null) ? getTypedMethod(clsAm, "a", false, void.class, short.class, byte.class) : null;
                    if (amInst == null || mGetItem == null) {
                        lastCleanStatus = "Không tìm thấy hàm chuyển rương (nro.am.d).";
                        return;
                    }

                    byte typeByte = toBox ? (byte) 1 : (byte) 0;
                    boolean confirmed = false;
                    int finalSlot = initSlot0;
                    String menuDiag = "";
                    int srcTotalBefore = -1, srcTotalAfter = -1;
                    int dstTotalBefore = -1, dstTotalAfter = -1;
                    int bagFreeNow = -1, boxFreeNow = -1;
                    String earlyFailMsg = null;

                    Field fBoxField = getTypedFieldByTypeName(myChar.getClass(), "c", "nro.cD[]");
                    Field fBagField = getTypedFieldByTypeName(myChar.getClass(), "b", "nro.cD[]");
                    String[] chestMenuKeys = new String[] {
                        "mở rương", "mo ruong", "xem rương", "xem ruong",
                        "rương đồ", "ruong do", "rương", "ruong", "lấy đồ", "lay do"
                    };

                    for (int attempt = 0; attempt < (traveledToHouse ? 3 : 2) && !confirmed && running; attempt++) {
                        if (attempt > 0) {
                            Thread.sleep(1800L);
                            try {
                                if (chestNpcObj != null && npcX >= 0 && npcY >= 0) {
                                    Method mTpRetry = (clsF != null) ? getTypedMethod(clsF, "a", true, void.class, int.class, int.class) : null;
                                    if (mTpRetry != null) {
                                        mTpRetry.invoke(null, Integer.valueOf(npcX), Integer.valueOf(npcY));
                                        Thread.sleep(500L);
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                        if (chestNpcId >= 0 && mOpenNpc != null) {
                            closeNpcMenuSafely();
                            Object boxRefBeforeOpen = (fBoxField != null) ? fBoxField.get(myChar) : null;
                            try {
                                mOpenNpc.invoke(amInst, Integer.valueOf(chestNpcId));
                            } catch (Throwable ignored) {}
                            long openDeadline = System.currentTimeMillis() + 1800L;
                            boolean menuOpened = false;
                            while (running && System.currentTimeMillis() < openDeadline) {
                                Thread.sleep(150);
                                if (isNpcMenuOpen()) {
                                    menuOpened = true;
                                    break;
                                }
                                Object curBoxRef = (fBoxField != null) ? fBoxField.get(myChar) : null;
                                if (curBoxRef != null && curBoxRef != boxRefBeforeOpen) {
                                    Thread.sleep(150);
                                    break;
                                }
                            }
                            if (menuOpened) {
                                String[] diagOut = new String[] { "" };
                                int menuIdx = readOpenNpcMenuIndex(chestMenuKeys, diagOut);
                                menuDiag = diagOut[0];
                                if (menuIdx >= 0 && mConfirmMenu != null) {
                                    Object boxRefBeforeConfirm = (fBoxField != null) ? fBoxField.get(myChar) : null;
                                    try {
                                        mConfirmMenu.invoke(amInst, Short.valueOf((short) chestNpcId), Byte.valueOf((byte) menuIdx));
                                    } catch (Throwable ignored) {}
                                    long cfDeadline = System.currentTimeMillis() + 1800L;
                                    while (running && System.currentTimeMillis() < cfDeadline) {
                                        Thread.sleep(150);
                                        Object curBoxRef = (fBoxField != null) ? fBoxField.get(myChar) : null;
                                        if ((curBoxRef != null && curBoxRef != boxRefBeforeConfirm) || !isNpcMenuOpen()) {
                                            Thread.sleep(200);
                                            break;
                                        }
                                    }
                                }
                            }
                        }

                        // Re-read BOTH src and dst AFTER chest open/refresh so we never compare against stale refs
                        Object rawSrcNow = fSrc.get(myChar);
                        Object rawDstNow = fDst.get(myChar);
                        if (!(rawSrcNow instanceof Object[])) {
                            earlyFailMsg = toBox ? "Chưa đọc được hành trang sau khi mở rương." : "Chưa đồng bộ được rương đồ từ máy chủ.";
                            continue;
                        }
                        Object[] srcArr = (Object[]) rawSrcNow;
                        Object[] dstArr = (rawDstNow instanceof Object[]) ? (Object[]) rawDstNow : null;
                        Object[] curBag = (fBagField != null && fBagField.get(myChar) instanceof Object[]) ? (Object[]) fBagField.get(myChar) : null;
                        Object[] curBox = (fBoxField != null && fBoxField.get(myChar) instanceof Object[]) ? (Object[]) fBoxField.get(myChar) : null;
                        bagFreeNow = countFreeSlots(curBag);
                        boxFreeNow = countFreeSlots(curBox);

                        int slot = findItemSlot(srcArr, initSlot0, initTid, initQty);
                        if (slot < 0) {
                            earlyFailMsg = "Không tìm thấy " + initName + " sau khi mở rương (có thể đã chuyển).";
                            break;
                        }
                        if (slot > 127) {
                            earlyFailMsg = "Vị trí ô " + (slot + 1) + " vượt giới hạn giao thức (128).";
                            break;
                        }
                        finalSlot = slot;
                        Object itemSnap = srcArr[slot];
                        int snapTid = getItemTemplateIdSafe(itemSnap);
                        int snapQty = getItemQtySafe(itemSnap);
                        int snapType = getItemTypeSafe(itemSnap);
                        if (fromBox && dstArr != null && countFreeSlots(dstArr) == 0 && !canStackIntoDestination(dstArr, snapTid, snapType, snapQty)) {
                            earlyFailMsg = "Hành trang đã đầy, không thể lấy " + initName + " từ rương.";
                            break;
                        }
                        if (toBox && dstArr != null && dstArr.length > 0 && countFreeSlots(dstArr) == 0 && !canStackIntoDestination(dstArr, snapTid, snapType, snapQty)) {
                            earlyFailMsg = "Rương đồ đã đầy, không thể cất thêm " + initName + ".";
                            break;
                        }

                        srcTotalBefore = countItemTemplateQty(srcArr, snapTid);
                        dstTotalBefore = (dstArr != null) ? countItemTemplateQty(dstArr, snapTid) : 0;
                        srcTotalAfter = srcTotalBefore;
                        dstTotalAfter = dstTotalBefore;

                        mGetItem.invoke(amInst, Byte.valueOf(typeByte), Byte.valueOf((byte) slot));

                        long confirmDeadline = System.currentTimeMillis() + 2500L;
                        while (running && System.currentTimeMillis() < confirmDeadline) {
                            Thread.sleep(150);
                            Object curRawSrc = fSrc.get(myChar);
                            Object curRawDst = fDst.get(myChar);
                            Object[] curSrcArr = (curRawSrc instanceof Object[]) ? (Object[]) curRawSrc : null;
                            Object[] curDstArr = (curRawDst instanceof Object[]) ? (Object[]) curRawDst : null;
                            srcTotalAfter = (curSrcArr != null) ? countItemTemplateQty(curSrcArr, snapTid) : srcTotalBefore;
                            dstTotalAfter = (curDstArr != null) ? countItemTemplateQty(curDstArr, snapTid) : dstTotalBefore;
                            if (dstTotalAfter > dstTotalBefore || srcTotalAfter < srcTotalBefore) {
                                confirmed = true;
                                break;
                            }
                            if (curSrcArr == srcArr) {
                                if (slot >= curSrcArr.length || curSrcArr[slot] == null ||
                                    getItemTemplateIdSafe(curSrcArr[slot]) != snapTid ||
                                    getItemQtySafe(curSrcArr[slot]) < snapQty) {
                                    confirmed = true;
                                    break;
                                }
                            }
                        }
                    }

                    // Close any chest/NPC popup cleanly before flying back
                    closeNpcMenuSafely();
                    try { dismissDialog(); } catch (Throwable ignored) {}

                    if (confirmed) {
                        lastCleanStatus = (toBox ? "Đã cất " : "Đã lấy ") + initName +
                            (returnMap >= 0 && returnMap != houseMap ? " — đang quay lại Map " + returnMap + "." : ".");
                        System.out.println("[BOX_TRANSFER] Confirmed " + direction + " slot=" + (finalSlot + 1) +
                            " (" + initName + ", tid=" + initTid + ", npc=" + chestNpcId + "/" + chestNpcName +
                            ", srcQty=" + srcTotalBefore + "->" + srcTotalAfter +
                            ", dstQty=" + dstTotalBefore + "->" + dstTotalAfter + ")");
                    } else if (earlyFailMsg != null) {
                        lastCleanStatus = earlyFailMsg;
                        System.out.println("[BOX_TRANSFER] Aborted " + direction + ": " + earlyFailMsg +
                            " (map=" + houseMap + ", npc=" + chestNpcId + "/" + chestNpcName + ", menu=" + menuDiag + ")");
                    } else {
                        int failCx = -1, failCy = -1;
                        try {
                            Field fCx = getTypedField(myChar.getClass(), "gv", int.class);
                            Field fCy = getTypedField(myChar.getClass(), "gA", int.class);
                            if (fCx != null) failCx = fCx.getInt(myChar);
                            if (fCy != null) failCy = fCy.getInt(myChar);
                        } catch (Throwable ignored) {}
                        lastCleanStatus = "Chưa " + (toBox ? "cất được " : "lấy được ") + initName +
                            " (map " + houseMap + ", pos=" + failCx + "," + failCy +
                            ", npc=" + chestNpcId + (chestNpcName.isEmpty() ? "" : ":" + chestNpcName) + "@" + npcX + "," + npcY +
                            ", slot=" + (finalSlot + 1) + ", túi trống=" + bagFreeNow + ", rương trống=" + boxFreeNow + ").";
                        System.out.println("[BOX_TRANSFER] Server did not move " + direction + " slot=" + (finalSlot + 1) +
                            " (" + initName + ", tid=" + initTid + ", pos=" + failCx + "," + failCy +
                            ", npc=" + chestNpcId + "/" + chestNpcName + "@" + npcX + "," + npcY +
                            ", menu=[" + menuDiag + "], bagFree=" + bagFreeNow + ", boxFree=" + boxFreeNow +
                            ", srcQty=" + srcTotalBefore + "->" + srcTotalAfter +
                            ", dstQty=" + dstTotalBefore + "->" + dstTotalAfter + ")");
                    }

                    // Goback to previous map & zone immediately
                    if (returnMap >= 0 && returnMap != houseMap) {
                        travelToMap(returnMap);
                        if (!autoFarmActive && returnZone >= 0) {
                            long retDeadline = System.currentTimeMillis() + 16000L;
                            while (running && System.currentTimeMillis() < retDeadline) {
                                Thread.sleep(600);
                                checkAndUnstickXmap();
                                int nm = (fH != null) ? fH.getInt(null) : -1;
                                if (nm == returnMap) {
                                    executeModAction("k" + returnZone);
                                    break;
                                }
                            }
                        }
                    }
                } catch (Throwable ex) {
                    lastCleanStatus = "Lỗi chuyển rương: " + ex.getMessage();
                    System.out.println("[BOX_TRANSFER] error: " + ex);
                } finally {
                    cleaningBag = false;
                    cleaningBagSinceMs = 0L;
                    lastWatchdogTravelMs = 0L;
                }
            }
        }, "NRO-BoxTransfer-Worker");
        t.setDaemon(true);
        t.start();
        return true;
    }

    private static int getItemQtySafe(Object item) {
        if (item == null) return 0;
        try {
            Field fQty = getTypedField(item.getClass(), "jt", int.class);
            int q = (fQty != null) ? fQty.getInt(item) : 1;
            return (q > 0) ? q : 1;
        } catch (Throwable ignored) { return 1; }
    }

    private static int getItemTypeSafe(Object item) {
        if (item == null) return -1;
        try {
            Field fTpl = getTypedFieldByTypeName(item.getClass(), "a", "nro.cH");
            Object tpl = (fTpl != null) ? fTpl.get(item) : null;
            Field fType = (tpl != null) ? getTypedField(tpl.getClass(), "aJ", byte.class) : null;
            return (fType != null) ? fType.getByte(tpl) : -1;
        } catch (Throwable ignored) { return -1; }
    }

    private static int countFreeSlots(Object[] arr) {
        if (arr == null) return -1;
        int free = 0;
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == null) free++;
        }
        return free;
    }

    private static int countItemTemplateQty(Object[] arr, int templateId) {
        if (arr == null || templateId < 0) return 0;
        int total = 0;
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] != null && getItemTemplateIdSafe(arr[i]) == templateId) {
                total += getItemQtySafe(arr[i]);
            }
        }
        return total;
    }

    private static int findItemSlot(Object[] arr, int preferredSlot0, int templateId, int preferredQty) {
        if (arr == null) return -1;
        if (preferredSlot0 >= 0 && preferredSlot0 < arr.length && arr[preferredSlot0] != null) {
            if (templateId < 0 || getItemTemplateIdSafe(arr[preferredSlot0]) == templateId) {
                return preferredSlot0;
            }
        }
        if (templateId < 0) return -1;
        if (preferredQty > 0) {
            for (int i = 0; i < arr.length; i++) {
                if (arr[i] != null && getItemTemplateIdSafe(arr[i]) == templateId && getItemQtySafe(arr[i]) == preferredQty) {
                    return i;
                }
            }
        }
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] != null && getItemTemplateIdSafe(arr[i]) == templateId) {
                return i;
            }
        }
        return -1;
    }

    private static boolean canStackIntoDestination(Object[] dst, int templateId, int itemType, int srcQty) {
        if (dst == null || templateId < 0) return false;
        // Equipment slots (Áo/Quần/Găng/Giày/Rađa/Cải trang/Đeo lưng/Thú cưỡi/Ván bay/Giáp tập luyện) never stack
        if ((itemType >= 0 && itemType <= 5) || itemType == 11 || itemType == 23 || itemType == 24 || itemType == 32) {
            return false;
        }
        for (int i = 0; i < dst.length; i++) {
            Object it = dst[i];
            if (it == null || getItemTemplateIdSafe(it) != templateId) continue;
            int dstQty = getItemQtySafe(it);
            if (srcQty > 1 || dstQty > 1) return true;
            if (itemType == 6 || itemType == 12 || itemType == 14 || itemType == 27 ||
                itemType == 29 || itemType == 30 || itemType == 31) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNpcMenuOpen() {
        try {
            Class<?> clsCr = getGameClass("nro.cr");
            Field fMenu = (clsCr != null) ? getTypedFieldByTypeName(clsCr, "a", "nro.cL") : null;
            Object menuObj = (fMenu != null) ? fMenu.get(null) : null;
            if (menuObj == null) return false;
            Field fShow = getTypedField(menuObj.getClass(), "aJ", boolean.class);
            return (fShow != null) && fShow.getBoolean(menuObj);
        } catch (Throwable ignored) { return false; }
    }

    private static int readOpenNpcMenuIndex(String[] keywords, String[] diagOut) {
        try {
            Class<?> clsCr = getGameClass("nro.cr");
            Field fMenu = (clsCr != null) ? getTypedFieldByTypeName(clsCr, "a", "nro.cL") : null;
            Object menuObj = (fMenu != null) ? fMenu.get(null) : null;
            if (menuObj == null) return -2;
            Field fShow = getTypedField(menuObj.getClass(), "aJ", boolean.class);
            if (fShow == null || !fShow.getBoolean(menuObj)) return -2;
            Field fVec = getTypedFieldByTypeName(menuObj.getClass(), "t", "nro.cS");
            Object rawVec = (fVec != null) ? fVec.get(menuObj) : null;
            if (!(rawVec instanceof Vector)) return -2;
            Vector mv = (Vector) rawVec;
            StringBuilder msb = new StringBuilder();
            int foundIdx = -1;
            int bestKeyRank = Integer.MAX_VALUE;
            for (int mi = 0; mi < mv.size(); mi++) {
                Object cmdObj = mv.elementAt(mi);
                if (cmdObj == null) continue;
                String lbl = "";
                Field fLbl = getTypedField(cmdObj.getClass(), "a", String.class);
                if (fLbl != null && fLbl.get(cmdObj) != null) {
                    lbl = String.valueOf(fLbl.get(cmdObj));
                } else {
                    Field fLbl2 = getTypedField(cmdObj.getClass(), "J", String.class);
                    if (fLbl2 != null && fLbl2.get(cmdObj) != null) lbl = String.valueOf(fLbl2.get(cmdObj));
                }
                if (msb.length() > 0) msb.append("|");
                msb.append(mi).append(":").append(lbl.replace('\n', ' ').trim());
                String lowLbl = lbl.toLowerCase(Locale.ROOT);
                if (keywords != null) {
                    for (int ki = 0; ki < keywords.length && ki < bestKeyRank; ki++) {
                        if (lowLbl.contains(keywords[ki])) {
                            bestKeyRank = ki;
                            foundIdx = mi;
                            break;
                        }
                    }
                }
            }
            if (diagOut != null && diagOut.length > 0) diagOut[0] = msb.toString();
            return foundIdx;
        } catch (Throwable ignored) { return -2; }
    }

    private static void closeNpcMenuSafely() {
        try {
            Class<?> clsCL = getGameClass("nro.cL");
            Method mHx = (clsCL != null) ? getTypedMethod(clsCL, "hX", true, void.class) : null;
            if (mHx != null) mHx.invoke(null);
        } catch (Throwable ignored) {}
    }

    private static String getTodayVnDate() {
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("GMT+7"));
        return sdf.format(new Date());
    }

    private static String sanitizeFreeCharmKeywords(String raw) {
        if (raw == null) return "";
        String cleaned = raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
        if (cleaned.length() > 240) cleaned = cleaned.substring(0, 240).trim();
        return cleaned;
    }

    // Identifies the character in game (server + name) so each account claims its own daily charm.
    private static String getFreeCharmKey() {
        try {
            Object myChar = getMyChar();
            Field fName = (myChar != null) ? getTypedField(myChar.getClass(), "gu", String.class) : null;
            Object name = (fName != null) ? fName.get(myChar) : null;
            if (name == null || String.valueOf(name).trim().isEmpty()) return "";
            Class<?> clsAk = getGameClass("nro.ak");
            Field fSv = (clsAk != null) ? getTypedField(clsAk, "dn", int.class) : null;
            int sv = (fSv != null) ? fSv.getInt(null) : -1;
            return freeCharmKeyFor(sv, String.valueOf(name));
        } catch (Throwable ignored) {
            return "";
        }
    }

    static String freeCharmKeyFor(int serverIdx, String charName) {
        return serverIdx + ":" + Integer.toHexString(charName.trim().toLowerCase(Locale.ROOT).hashCode());
    }

    static boolean isFreeCharmDone(String done, String day, String key) {
        return done != null && !key.isEmpty() && done.startsWith(day + ",") && (done + ",").contains("," + key + ",");
    }

    static String addFreeCharmDone(String done, String day, String key) {
        if (key.isEmpty() || isFreeCharmDone(done, day, key)) return done;
        return ((done != null && done.startsWith(day + ",")) ? done : day) + "," + key;
    }

    private static synchronized void markFreeCharmClaimed(String day, String key) {
        freeCharmDone = addFreeCharmDone(freeCharmDone, day, key);
        saveAutoFarmState();
    }

    private static boolean isFreeCharmTodayClaimed() {
        return isFreeCharmDone(freeCharmDone, getTodayVnDate(), getFreeCharmKey());
    }

    private static String readActiveDialogTextSafe() {
        try {
            Class<?> clsCr = getGameClass("nro.cr");
            Field fCurDlg = (clsCr != null) ? getTypedFieldByTypeName(clsCr, "a", "nro.bR") : null;
            Object dlg = (fCurDlg != null) ? fCurDlg.get(null) : null;
            return (dlg != null) ? extractDialogText(dlg) : "";
        } catch (Throwable ignored) { return ""; }
    }

    private static int getTotalGoldSafe() {
        try {
            Object myChar = getMyChar();
            if (myChar == null) return -1;
            Field fGold = getTypedField(myChar.getClass(), "av", long.class);
            if (fGold != null) {
                long g = fGold.getLong(myChar);
                return (g > Integer.MAX_VALUE) ? Integer.MAX_VALUE : (int) g;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static List<String> buildFreeCharmKeywords(String overrideKw, String[] defaults) {
        List<String> keys = new ArrayList<String>();
        String src = (overrideKw != null && !overrideKw.trim().isEmpty()) ? overrideKw : freeCharmKeywords;
        if (src != null && !src.trim().isEmpty()) {
            String[] parts = src.split("[,;|]");
            for (int i = 0; i < parts.length; i++) {
                String p = parts[i].trim().toLowerCase(Locale.ROOT);
                if (!p.isEmpty() && !keys.contains(p)) keys.add(p);
            }
        }
        if (defaults != null) {
            for (int i = 0; i < defaults.length; i++) {
                String d = defaults[i].toLowerCase(Locale.ROOT);
                if (!keys.contains(d)) keys.add(d);
            }
        }
        return keys;
    }

    private static boolean isUnsafeCharmMenuLabel(String lowLbl) {
        if (lowLbl == null || lowLbl.isEmpty()) return true;
        String[] hardBlocked = new String[] {
            "cửa hàng", "cua hang", "shop", "mua ", "mua\n", "nâng cấp", "nang cap",
            "ép sao", "ep sao", "pha lê", "pha le", "chế tạo", "che tao", "võ đài", "vo dai",
            "đấu trường", "dau truong", "bông tai", "bong tai", "giải tán", "giai tan",
            "từ chối", "tu choi", "đóng", "dong", "thoát", "thoat", "quay lại", "quay lai",
            "hủy", "huy", "mở rộng", "mo rong", "mở khóa", "mo khoa"
        };
        for (int i = 0; i < hardBlocked.length; i++) {
            if (lowLbl.contains(hardBlocked[i])) return true;
        }
        if (lowLbl.equals("mua")) return true;
        boolean explicitFree = lowLbl.contains("miễn phí") || lowLbl.contains("mien phi") ||
            lowLbl.contains("0 ngọc") || lowLbl.contains("0 ngoc") ||
            lowLbl.contains("0 vàng") || lowLbl.contains("0 vang") || lowLbl.contains("free");
        if (!explicitFree) {
            if (lowLbl.contains("ngọc") || lowLbl.contains("ngoc") ||
                lowLbl.contains("vàng") || lowLbl.contains("vang") ||
                lowLbl.contains("hồng ngọc") || lowLbl.contains("hong ngoc")) {
                return true;
            }
        }
        return false;
    }

    private static int readSafeFreeCharmMenuIndex(List<String> keywords, String[] diagOut) {
        try {
            Class<?> clsCr = getGameClass("nro.cr");
            Field fMenu = (clsCr != null) ? getTypedFieldByTypeName(clsCr, "a", "nro.cL") : null;
            Object menuObj = (fMenu != null) ? fMenu.get(null) : null;
            if (menuObj == null) return -2;
            Field fShow = getTypedField(menuObj.getClass(), "aJ", boolean.class);
            if (fShow == null || !fShow.getBoolean(menuObj)) return -2;
            Field fVec = getTypedFieldByTypeName(menuObj.getClass(), "t", "nro.cS");
            Object rawVec = (fVec != null) ? fVec.get(menuObj) : null;
            if (!(rawVec instanceof Vector)) return -2;
            Vector mv = (Vector) rawVec;
            StringBuilder msb = new StringBuilder();
            int foundIdx = -1;
            int bestRank = Integer.MAX_VALUE;
            for (int mi = 0; mi < mv.size(); mi++) {
                Object cmdObj = mv.elementAt(mi);
                if (cmdObj == null) continue;
                String lbl = "";
                Field fLbl = getTypedField(cmdObj.getClass(), "a", String.class);
                if (fLbl != null && fLbl.get(cmdObj) != null) {
                    lbl = String.valueOf(fLbl.get(cmdObj));
                } else {
                    Field fLbl2 = getTypedField(cmdObj.getClass(), "J", String.class);
                    if (fLbl2 != null && fLbl2.get(cmdObj) != null) lbl = String.valueOf(fLbl2.get(cmdObj));
                }
                String cleanLbl = lbl.replace('\n', ' ').replace('\r', ' ').trim();
                if (msb.length() > 0) msb.append("|");
                msb.append(mi).append(":").append(cleanLbl);
                String lowLbl = cleanLbl.toLowerCase(Locale.ROOT);
                if (isUnsafeCharmMenuLabel(lowLbl)) continue;
                for (int ki = 0; ki < keywords.size() && ki < bestRank; ki++) {
                    if (lowLbl.contains(keywords.get(ki))) {
                        bestRank = ki;
                        foundIdx = mi;
                        break;
                    }
                }
            }
            if (diagOut != null && diagOut.length > 0) diagOut[0] = msb.toString();
            return foundIdx;
        } catch (Throwable ignored) { return -2; }
    }

    private static boolean isAlreadyClaimedText(String text) {
        if (text == null || text.isEmpty()) return false;
        String l = text.toLowerCase(Locale.ROOT);
        return l.contains("đã nhận") || l.contains("da nhan") ||
               l.contains("quay lại ngày mai") || l.contains("quay lai ngay mai") ||
               l.contains("hết lượt") || l.contains("het luot") ||
               l.contains("hôm nay bạn đã") || l.contains("hom nay ban da");
    }

    private static boolean isCostWarningDialog(String text) {
        if (text == null || text.isEmpty()) return false;
        String l = text.toLowerCase(Locale.ROOT);
        boolean free = l.contains("miễn phí") || l.contains("mien phi") || l.contains("0 ngọc") || l.contains("0 vàng");
        if (free) return false;
        return l.contains("ngọc") || l.contains("ngoc") || l.contains("vàng") || l.contains("vang") ||
               l.contains("tốn") || l.contains("ton ") || l.contains("trừ") || l.contains("mua");
    }

    private static boolean isClaimSuccessDialog(String text) {
        if (text == null || text.isEmpty()) return false;
        String l = text.toLowerCase(Locale.ROOT);
        return l.contains("nhận được") || l.contains("nhan duoc") ||
               l.contains("nhận thành công") || l.contains("nhan thanh cong") ||
               l.contains("chúc mừng") || l.contains("chuc mung") ||
               l.contains("thành công") || l.contains("thanh cong") ||
               l.contains("tặng") || (l.contains("bùa") && (l.contains("giờ") || l.contains("phút") || l.contains("1h")));
    }

    private static String extractMenuLabelAt(String diag, int targetIdx) {
        if (diag == null || diag.isEmpty() || targetIdx < 0) return "";
        String prefix = targetIdx + ":";
        String[] parts = diag.split("\\|");
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].startsWith(prefix)) {
                return parts[i].substring(prefix.length()).trim();
            }
        }
        return "";
    }

    private static boolean isExplicitFreeCharmLabel(String lowLbl, String kwOverride) {
        if (lowLbl == null || lowLbl.isEmpty()) return false;
        if (lowLbl.contains("bùa miễn phí") || lowLbl.contains("bua mien phi") ||
            lowLbl.contains("thưởng bùa") || lowLbl.contains("thuong bua") ||
            lowLbl.contains("nhận bùa") || lowLbl.contains("nhan bua") ||
            lowLbl.contains("miễn phí") || lowLbl.contains("mien phi") ||
            lowLbl.contains("điểm danh") || lowLbl.contains("diem danh")) {
            return true;
        }
        String src = (kwOverride != null && !kwOverride.trim().isEmpty()) ? kwOverride : freeCharmKeywords;
        if (src != null && !src.trim().isEmpty()) {
            String[] parts = src.split("[,;|]");
            for (int i = 0; i < parts.length; i++) {
                String p = parts[i].trim().toLowerCase(Locale.ROOT);
                if (!p.isEmpty() && lowLbl.contains(p)) return true;
            }
        }
        return false;
    }

    private static int countOccupiedBagSlots(Object myChar) {
        if (myChar == null) return -1;
        try {
            Field fBag = getTypedFieldByTypeName(myChar.getClass(), "b", "nro.cD[]");
            Object raw = (fBag != null) ? fBag.get(myChar) : null;
            if (!(raw instanceof Object[])) return -1;
            Object[] arr = (Object[]) raw;
            int total = 0;
            for (int i = 0; i < arr.length; i++) {
                if (arr[i] != null) total += getItemQtySafe(arr[i]);
            }
            return total;
        } catch (Throwable ignored) { return -1; }
    }

    // Travel to Bà Hạt Mít at Vách núi Aru/Moori/Kakarot (Map 42 + gender), click safe free-charm menu
    // (1-2 steps, strictly blocking paid/upgrade/arena options), persist daily GMT+7 claim marker, then return to farm map.
    public static synchronized boolean startClaimFreeCharmWorker(final boolean manual, final String keywordOverride) {
        if (claimingFreeCharm || buyingTdlt || cleaningBag) {
            lastFreeCharmStatus = "Đang bận tác vụ khác (nhận bùa / mua TDLT / dọn đồ).";
            return false;
        }
        if (!isMidletLoaded() || getMyChar() == null) {
            lastFreeCharmStatus = "Chưa vào trong game.";
            return false;
        }
        try {
            Class<?> clsF = getGameClass("nro.F");
            if (clsF != null) {
                Method mDead = getTypedMethod(clsF, "d", true, boolean.class);
                if (mDead != null && Boolean.TRUE.equals(mDead.invoke(null))) {
                    lastFreeCharmStatus = "Nhân vật đang chết, tạm hoãn nhận bùa miễn phí.";
                    return false;
                }
            }
        } catch (Throwable ignored) {}

        final String today = getTodayVnDate();
        final String charmKey = getFreeCharmKey();
        if (!manual && (charmKey.isEmpty() || isFreeCharmDone(freeCharmDone, today, charmKey))) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (!manual && lastFreeCharmFailMs > 0L && (now - lastFreeCharmFailMs < 600000L)) {
            return false;
        }

        final String kwSnap = sanitizeFreeCharmKeywords(keywordOverride);
        claimingFreeCharm = true;
        claimingFreeCharmSinceMs = now;
        freeCharmPendingAfterReconnect = false;
        lastFreeCharmStatus = "Đang bay tới Bà Hạt Mít (Vách núi) để nhận bùa miễn phí...";

        Thread t = new Thread(new Runnable() {
            public void run() {
                int returnMap = -1;
                int returnZone = -1;
                try {
                    Object myChar = getMyChar();
                    if (myChar == null) return;
                    int gender = 0;
                    Field fGender = getTypedField(myChar.getClass(), "hH", int.class);
                    if (fGender != null) {
                        int g = fGender.getInt(myChar);
                        if (g >= 0 && g <= 2) gender = g;
                    }
                    int targetMap = 42 + gender; // 42: Vách núi Aru, 43: Vách núi Moori, 44: Vách núi Kakarot

                    Class<?> clsAv = getGameClass("nro.av");
                    Class<?> clsCt = getGameClass("nro.ct");
                    Class<?> clsF = getGameClass("nro.F");
                    Class<?> clsAm = getGameClass("nro.am");
                    Field fH = (clsAv != null) ? getTypedField(clsAv, "h", int.class) : null;
                    Field fJ = (clsAv != null) ? getTypedField(clsAv, "j", int.class) : null;
                    int origMap = (fH != null) ? fH.getInt(null) : -1;
                    int origZone = (fJ != null) ? fJ.getInt(null) : -1;
                    returnMap = (autoFarmMap >= 0) ? autoFarmMap : origMap;
                    returnZone = (autoFarmZone >= 0) ? autoFarmZone : origZone;

                    pauseAutoForTravel(targetMap);
                    int curMap = origMap;
                    if (curMap != targetMap) {
                        System.out.println("[FREE_CHARM] Traveling from map " + curMap + " -> Map " + targetMap + " (Bà Hạt Mít)...");
                        if (!travelToMap(targetMap)) {
                            lastFreeCharmFailMs = System.currentTimeMillis();
                            lastFreeCharmStatus = "Chưa kích hoạt được Xmap tới Map " + targetMap + ".";
                            return;
                        }
                        long deadline = System.currentTimeMillis() + 35000L;
                        boolean retriedTravel = false;
                        while (running && System.currentTimeMillis() < deadline) {
                            Thread.sleep(600);
                            checkAndUnstickXmap();
                            curMap = (fH != null) ? fH.getInt(null) : -1;
                            if (curMap == targetMap) break;
                            Class<?> cls_f = getGameClass("nro.f");
                            Field fE = (cls_f != null) ? getTypedField(cls_f, "e", boolean.class) : null;
                            if (!retriedTravel && fE != null && !fE.getBoolean(null)) {
                                retriedTravel = true;
                                travelToMap(targetMap);
                            }
                        }
                    }
                    if (curMap != targetMap) {
                        lastFreeCharmFailMs = System.currentTimeMillis();
                        lastFreeCharmStatus = "Chưa tới được Map " + targetMap + " sau 35s (đang ở map " + curMap + ").";
                        return;
                    }
                    stopXmap();
                    Thread.sleep(1000L);

                    // Poll for Bà Hạt Mít NPC (name contains "hạt mít"/"hat mit", then templateId == 21)
                    int npcId = -1;
                    String npcName = "";
                    Object npcObj = null;
                    int npcX = -1, npcY = -1;
                    StringBuilder npcListSb = new StringBuilder();
                    Field fNpcs = (clsCt != null) ? getTypedFieldByTypeName(clsCt, "aa", "nro.cS") : null;
                    long npcDeadline = System.currentTimeMillis() + 3500L;
                    while (running) {
                        try {
                            npcListSb.setLength(0);
                            Vector npcs = (fNpcs != null) ? (Vector) fNpcs.get(null) : null;
                            if (npcs != null && npcs.size() > 0) {
                                int id21Id = -1, id21X = -1, id21Y = -1;
                                String id21Name = "";
                                Object id21Obj = null;
                                for (int i = 0; i < npcs.size(); i++) {
                                    Object npc = npcs.elementAt(i);
                                    if (npc == null) continue;
                                    Field fTpl = getTypedFieldByTypeName(npc.getClass(), "a", "nro.cW");
                                    Object tpl = (fTpl != null) ? fTpl.get(npc) : null;
                                    Field fId = (tpl != null) ? getTypedField(tpl.getClass(), "bA", int.class) : null;
                                    Field fNm = (tpl != null) ? getTypedField(tpl.getClass(), "a", String.class) : null;
                                    int nid = (fId != null) ? fId.getInt(tpl) : -1;
                                    String nm = (fNm != null && fNm.get(tpl) != null) ? String.valueOf(fNm.get(tpl)) : "";
                                    if (npcListSb.length() > 0) npcListSb.append(",");
                                    npcListSb.append(nid).append(":").append(nm);
                                    Field fNx = getTypedField(npc.getClass(), "gv", int.class);
                                    Field fNy = getTypedField(npc.getClass(), "gA", int.class);
                                    int nx = (fNx != null) ? fNx.getInt(npc) : -1;
                                    int ny = (fNy != null) ? fNy.getInt(npc) : -1;
                                    String lowNm = nm.toLowerCase(Locale.ROOT);
                                    if (lowNm.contains("hạt mít") || lowNm.contains("hat mit")) {
                                        npcObj = npc; npcId = nid; npcName = nm; npcX = nx; npcY = ny;
                                        break;
                                    }
                                    if (nid == 21 && id21Obj == null) {
                                        id21Obj = npc; id21Id = nid; id21Name = nm; id21X = nx; id21Y = ny;
                                    }
                                }
                                if (npcObj == null && id21Obj != null) {
                                    npcObj = id21Obj; npcId = id21Id; npcName = id21Name; npcX = id21X; npcY = id21Y;
                                }
                                if (npcObj != null) break;
                            }
                        } catch (Throwable ignored) {}
                        if (System.currentTimeMillis() >= npcDeadline) break;
                        Thread.sleep(200);
                    }
                    if (npcObj == null || npcId < 0) {
                        lastFreeCharmFailMs = System.currentTimeMillis();
                        lastFreeCharmStatus = "Không tìm thấy Bà Hạt Mít ở Map " + targetMap + " [npcs=" + npcListSb.toString() + "].";
                        System.out.println("[FREE_CHARM] " + lastFreeCharmStatus);
                        return;
                    }

                    try {
                        Field fNpcFocus = getTypedFieldByTypeName(myChar.getClass(), "c", "nro.cV");
                        if (fNpcFocus != null) fNpcFocus.set(myChar, npcObj);
                    } catch (Throwable ignored) {}
                    try {
                        Method mTp = (clsF != null) ? getTypedMethod(clsF, "a", true, void.class, int.class, int.class) : null;
                        if (mTp != null && npcX >= 0 && npcY >= 0) {
                            mTp.invoke(null, Integer.valueOf(npcX), Integer.valueOf(npcY));
                            Thread.sleep(450);
                        }
                    } catch (Throwable ignored) {}

                    Method mAmA = (clsAm != null) ? getTypedMethodByReturnName(clsAm, "a", true, "nro.am") : null;
                    Object amInst = (mAmA != null) ? mAmA.invoke(null) : null;
                    Method mOpenNpc = (clsAm != null) ? getTypedMethod(clsAm, "Q", false, void.class, int.class) : null;
                    Method mConfirmMenu = (clsAm != null) ? getTypedMethod(clsAm, "a", false, void.class, short.class, byte.class) : null;
                    if (amInst == null || mOpenNpc == null || mConfirmMenu == null) {
                        lastFreeCharmFailMs = System.currentTimeMillis();
                        lastFreeCharmStatus = "Không tìm thấy hàm mở/chọn menu NPC (nro.am).";
                        return;
                    }

                    int gemsBefore = getTotalGemsSafe();
                    int goldBefore = getTotalGoldSafe();
                    int bagQtyBefore = countOccupiedBagSlots(myChar);

                    closeNpcMenuSafely();
                    try { dismissDialog(); } catch (Throwable ignored) {}
                    mOpenNpc.invoke(amInst, Integer.valueOf(npcId));

                    long openDeadline = System.currentTimeMillis() + 2000L;
                    boolean menuOpened = false;
                    String dlgText = "";
                    while (running && System.currentTimeMillis() < openDeadline) {
                        Thread.sleep(150);
                        if (isNpcMenuOpen()) {
                            menuOpened = true;
                            break;
                        }
                        dlgText = readActiveDialogTextSafe();
                        if (!dlgText.isEmpty()) break;
                    }

                    if (!menuOpened) {
                        if (isAlreadyClaimedText(dlgText)) {
                            markFreeCharmClaimed(today, charmKey);
                            lastFreeCharmFailMs = 0L;
                            lastFreeCharmStatus = "Hôm nay đã nhận bùa miễn phí (" + today + ").";
                            return;
                        }
                        lastFreeCharmFailMs = System.currentTimeMillis();
                        lastFreeCharmStatus = "Không mở được menu Bà Hạt Mít ở Map " + targetMap + (dlgText.isEmpty() ? "." : " [dlg=" + dlgText + "]");
                        System.out.println("[FREE_CHARM] " + lastFreeCharmStatus);
                        return;
                    }

                    List<String> step1Keys = buildFreeCharmKeywords(kwSnap, new String[] {
                        "thưởng bùa 1h ngẫu nhiên", "thuong bua 1h ngau nhien",
                        "thưởng bùa 1h", "thuong bua 1h", "thưởng bùa", "thuong bua",
                        "bùa 1h ngẫu nhiên", "bua 1h ngau nhien",
                        "bùa miễn phí", "bua mien phi", "nhận bùa", "nhan bua",
                        "miễn phí", "mien phi", "điểm danh", "diem danh",
                        "quà hằng ngày", "qua hang ngay", "quà hàng ngày", "qua hang ngay",
                        "quà ngày", "qua ngay", "phần thưởng", "phan thuong"
                    });
                    List<String> step2Keys = buildFreeCharmKeywords(kwSnap, new String[] {
                        "bùa miễn phí", "bua mien phi", "nhận bùa", "nhan bua",
                        "miễn phí", "mien phi", "nhận ngay", "nhan ngay",
                        "nhận", "nhan", "đồng ý", "dong y", "xác nhận", "xac nhan"
                    });

                    boolean explicitFreeAction = false;
                    String[] diag1 = new String[] { "" };
                    int idx1 = readSafeFreeCharmMenuIndex(step1Keys, diag1);
                    if (idx1 < 0) {
                        lastFreeCharmFailMs = System.currentTimeMillis();
                        lastFreeCharmStatus = "Chưa khớp mục nhận bùa miễn phí ở menu Bà Hạt Mít. [menu=" + diag1[0] + "]";
                        System.out.println("[FREE_CHARM] " + lastFreeCharmStatus);
                        return;
                    }
                    String chosenLbl = extractMenuLabelAt(diag1[0], idx1).toLowerCase(Locale.ROOT);
                    explicitFreeAction = isExplicitFreeCharmLabel(chosenLbl, kwSnap);

                    closeNpcMenuSafely();
                    mConfirmMenu.invoke(amInst, Short.valueOf((short) npcId), Byte.valueOf((byte) idx1));

                    // Wait for Step 2 submenu, dialog response, or bag/gem delta
                    boolean step2Opened = false;
                    dlgText = "";
                    long step1Wait = System.currentTimeMillis() + 1800L;
                    while (running && System.currentTimeMillis() < step1Wait) {
                        Thread.sleep(150);
                        if (isNpcMenuOpen()) {
                            step2Opened = true;
                            break;
                        }
                        dlgText = readActiveDialogTextSafe();
                        if (!dlgText.isEmpty()) break;
                    }

                    String diag2Str = "";
                    if (step2Opened) {
                        String[] diag2 = new String[] { "" };
                        int idx2 = readSafeFreeCharmMenuIndex(step2Keys, diag2);
                        diag2Str = diag2[0];
                        if (idx2 < 0) {
                            lastFreeCharmFailMs = System.currentTimeMillis();
                            lastFreeCharmStatus = "Chưa khớp menu con bước 2 khi nhận bùa. [menu1=" + idx1 + ":" + diag1[0] + " | menu2=" + diag2Str + "]";
                            System.out.println("[FREE_CHARM] " + lastFreeCharmStatus);
                            return;
                        }
                        String chosenLbl2 = extractMenuLabelAt(diag2Str, idx2).toLowerCase(Locale.ROOT);
                        if (isExplicitFreeCharmLabel(chosenLbl2, kwSnap)) explicitFreeAction = true;
                        closeNpcMenuSafely();
                        mConfirmMenu.invoke(amInst, Short.valueOf((short) npcId), Byte.valueOf((byte) idx2));
                        long step2Wait = System.currentTimeMillis() + 1800L;
                        while (running && System.currentTimeMillis() < step2Wait) {
                            Thread.sleep(150);
                            dlgText = readActiveDialogTextSafe();
                            if (!dlgText.isEmpty()) break;
                            int bagNow = countOccupiedBagSlots(myChar);
                            if (bagQtyBefore >= 0 && bagNow > bagQtyBefore) break;
                        }
                    }

                    if (isCostWarningDialog(dlgText)) {
                        lastFreeCharmFailMs = System.currentTimeMillis();
                        lastFreeCharmStatus = "Cảnh báo: hộp thoại yêu cầu chi phí nên đã hủy tự động! [dlg=" + dlgText + "]";
                        System.out.println("[FREE_CHARM] " + lastFreeCharmStatus);
                        return;
                    }

                    int gemsAfter = getTotalGemsSafe();
                    int goldAfter = getTotalGoldSafe();
                    int bagQtyAfter = countOccupiedBagSlots(myChar);
                    if (gemsBefore >= 0 && gemsAfter >= 0 && gemsAfter < gemsBefore) {
                        lastFreeCharmFailMs = System.currentTimeMillis();
                        lastFreeCharmStatus = "Cảnh báo: ngọc giảm (" + gemsBefore + " -> " + gemsAfter + "), tạm dừng tự nhận! [menu1=" + diag1[0] + "]";
                        System.out.println("[FREE_CHARM] " + lastFreeCharmStatus);
                        return;
                    }

                    boolean rewardSignal = isClaimSuccessDialog(dlgText) ||
                        (bagQtyBefore >= 0 && bagQtyAfter > bagQtyBefore) ||
                        (goldBefore >= 0 && goldAfter > goldBefore);
                    if (isAlreadyClaimedText(dlgText)) {
                        markFreeCharmClaimed(today, charmKey);
                        lastFreeCharmFailMs = 0L;
                        lastFreeCharmStatus = "Hôm nay đã nhận bùa miễn phí trước đó (" + today + ").";
                        System.out.println("[FREE_CHARM] " + lastFreeCharmStatus + " [dlg=" + dlgText + "]");
                    } else if (rewardSignal || (explicitFreeAction && dlgText.isEmpty())) {
                        markFreeCharmClaimed(today, charmKey);
                        lastFreeCharmFailMs = 0L;
                        lastFreeCharmStatus = (rewardSignal ? "Đã nhận bùa miễn phí tại Map " : "Đã bấm nhận bùa miễn phí (chờ hiệu lực buff) tại Map ") +
                            targetMap + " (" + today + ")" + (dlgText.isEmpty() ? "." : ": " + dlgText);
                        System.out.println("[FREE_CHARM] " + lastFreeCharmStatus +
                            " [npc=" + npcId + "/" + npcName + ", menu1=" + idx1 + ":" + diag1[0] +
                            (diag2Str.isEmpty() ? "" : ", menu2=" + diag2Str) +
                            ", gems=" + gemsBefore + "->" + gemsAfter +
                            ", bagQty=" + bagQtyBefore + "->" + bagQtyAfter + "]");
                    } else {
                        lastFreeCharmFailMs = System.currentTimeMillis();
                        lastFreeCharmStatus = "Chưa xác nhận được kết quả nhận bùa miễn phí. [menu1=" + diag1[0] +
                            (diag2Str.isEmpty() ? "" : ", menu2=" + diag2Str) +
                            (dlgText.isEmpty() ? "" : ", dlg=" + dlgText) + "]";
                        System.out.println("[FREE_CHARM] " + lastFreeCharmStatus);
                    }
                } catch (Throwable ex) {
                    lastFreeCharmFailMs = System.currentTimeMillis();
                    lastFreeCharmStatus = "Lỗi nhận bùa miễn phí: " + ex.getMessage();
                    System.out.println("[FREE_CHARM] error: " + ex);
                } finally {
                    closeNpcMenuSafely();
                    try { dismissDialog(); } catch (Throwable ignored) {}
                    try {
                        Class<?> clsAv = getGameClass("nro.av");
                        Field fH = (clsAv != null) ? getTypedField(clsAv, "h", int.class) : null;
                        int nowMap = (fH != null) ? fH.getInt(null) : -1;
                        if (returnMap >= 0 && nowMap != returnMap && running) {
                            System.out.println("[FREE_CHARM] Returning from map " + nowMap + " -> map " + returnMap + "...");
                            if (travelToMap(returnMap)) {
                                long retDeadline = System.currentTimeMillis() + 35000L;
                                while (running && System.currentTimeMillis() < retDeadline) {
                                    Thread.sleep(600);
                                    checkAndUnstickXmap();
                                    int nm = (fH != null) ? fH.getInt(null) : -1;
                                    if (nm == returnMap) break;
                                }
                            }
                        }
                        if (autoFarmActive) {
                            if (returnZone >= 0) {
                                Class<?> clsAv2 = getGameClass("nro.av");
                                Field fJ2 = (clsAv2 != null) ? getTypedField(clsAv2, "j", int.class) : null;
                                int nz = (fJ2 != null) ? fJ2.getInt(null) : -1;
                                if (nz != returnZone) {
                                    executeModAction("k" + returnZone);
                                    Thread.sleep(600);
                                }
                            }
                            applyFarmModeFlags(autoFarmMode);
                        }
                    } catch (Throwable ignored) {}
                    claimingFreeCharm = false;
                    claimingFreeCharmSinceMs = 0L;
                    lastWatchdogTravelMs = 0L;
                }
            }
        }, "NRO-FreeCharm-Worker");
        t.setDaemon(true);
        claimFreeCharmThread = t;
        t.start();
        return true;
    }

    private static int getItemTemplateIdSafe(Object item) {
        if (item == null) return -1;
        try {
            Field fTpl = getTypedFieldByTypeName(item.getClass(), "a", "nro.cH");
            Object tpl = (fTpl != null) ? fTpl.get(item) : null;
            Field fId = (tpl != null) ? getTypedField(tpl.getClass(), "N", short.class) : null;
            return (fId != null) ? (fId.getShort(tpl) & 0xFFFF) : -1;
        } catch (Throwable ignored) { return -1; }
    }

    private static String getItemNameSafe(Object item) {
        if (item == null) return "Item";
        try {
            Field fTpl = getTypedFieldByTypeName(item.getClass(), "a", "nro.cH");
            Object tpl = (fTpl != null) ? fTpl.get(item) : null;
            Field fN = (tpl != null) ? getTypedField(tpl.getClass(), "b", String.class) : null;
            return (fN != null && fN.get(tpl) != null) ? String.valueOf(fN.get(tpl)) : "Item";
        } catch (Throwable ignored) { return "Item"; }
    }

    // Apply the requested farming mode ("all", "tdlt", or "ts") immediately.
    // Note: in-game TDLT (nro.ct.cT -> nro.ct.dc()) ignores Auto Skill (nro.j.a) and ALWAYS picks the longest-cooldown
    // skill on the hotbar (e.g. Chiêu Masenko 780ms over Chiêu đấm Demon 400ms), and nro.p (mod_tdlt) re-enables cT.
    // So in default "all" (24/7 Auto) and "ts" modes, we keep nro.j.n (Tàn Sát) ON and nro.ct.cT/nro.p.z OFF
    // so the character strictly uses the exact Auto Skill list (saving MP and attacking faster!).
    // When "tdlt" mode is explicitly chosen, we enable nro.p.z/cT if TDLT is available, or fall back to up chay (ts=true, cT=false).
    public static void applyFarmModeFlags(String mode) {
        setModFlag("gb", true);
        setModFlag("anhat", true);
        setModFlag("xdh", true);
        setModFlag("checklag", true);
        setModFlag("alogin", true);
        setModFlag("sz", true);
        // Let our safer trash-only cleaner handle bag cleanup instead of blind built-in locdo racing with watchdog
        setModFlag("locdo", !autoCleanBag);
        try {
            Class<?> clsF = getGameClass("nro.F");
            if (clsF != null) {
                Field fAm = getTypedField(clsF, "aM", int.class);
                if (fAm != null && fAm.getInt(null) < 2) fAm.setInt(null, 2);
            }
        } catch (Throwable ignored) {}
        updateGobackTarget(autoFarmMap, autoFarmZone);
        if ("tdlt".equalsIgnoreCase(mode)) {
            setModFlag("tdlt", true);
            setModFlag("ts", farmFallbackActive);
        } else {
            // Both "all" (Smart Auto 24/7) and "ts" (up chay / Tàn Sát) strictly follow nro.j.a Auto Skills
            // unless user explicitly forced auto-buy TDLT ON and currently has active TDLT buff minutes.
            if (Boolean.TRUE.equals(autoBuyTdltPref) && getActiveTdltMinutes() > 0) {
                farmFallbackActive = false;
                setModFlag("tdlt", false);
                setModFlag("ts", false);
                try {
                    Class<?> clsCt = getGameClass("nro.ct");
                    Field fCt = (clsCt != null) ? getTypedField(clsCt, "cT", boolean.class) : null;
                    if (fCt != null) fCt.setBoolean(null, true);
                } catch (Throwable ignored) {}
            } else {
                farmFallbackActive = false;
                setModFlag("tdlt", false);
                setModFlag("ts", true);
            }
        }
    }

    // 24/7 Watchdog Thread: Ensures Auto-Launch from Launcher, Auto-Reconnect (alogin + sz) and Auto-Resume Farm
    private static synchronized void startWatchdogThread() {
        if (watchdogThread != null && watchdogThread.isAlive()) return;
        watchdogThread = new Thread(
            new GameBridgeAgent(TASK_WATCHDOG, null, null, null, 0, false, null, -1, null),
            "NRO-AutoFarm-Watchdog"
        );
        watchdogThread.setDaemon(true);
        watchdogThread.start();
    }

    private static boolean isDarkPixel(BufferedImage img, int x, int y) {
        int rgb = img.getRGB(x, y);
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        return r < 25 && g < 25 && b < 25;
    }

    private static boolean isOrangeButtonPixel(BufferedImage img, int x, int y) {
        int rgb = img.getRGB(x, y);
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        return r > 180 && g >= 85 && g <= 185 && b < 110;
    }

    // Auto-click the orange "Tải dữ liệu" button on the "Vui lòng tải dữ liệu để chơi" screen (240x360 center 120,236).
    // Uses both solid-black background checks and orange button pixel density so it never clicks the wrong screen.
    private static boolean maybeAutoClickDownloadDataScreen() {
        long now = System.currentTimeMillis();
        if (now - lastDownloadClickMs < 10000L) return false;
        if (!isMidletLoaded() || getNonCanvasLcduiContext() != null) return false;

        boolean matched = false;
        synchronized (screenshotLock) {
            try {
                Component comp = resolveCanvasComponent();
                if (comp == null) return false;
                if (reusableFrameImg == null) {
                    reusableFrameImg = new BufferedImage(240, 360, BufferedImage.TYPE_INT_RGB);
                }
                Graphics2D g2 = reusableFrameImg.createGraphics();
                try {
                    comp.paint(g2);
                } finally {
                    g2.dispose();
                }
                boolean bgDark =
                    isDarkPixel(reusableFrameImg, 20, 60) &&
                    isDarkPixel(reusableFrameImg, 220, 60) &&
                    isDarkPixel(reusableFrameImg, 20, 236) &&
                    isDarkPixel(reusableFrameImg, 220, 236) &&
                    isDarkPixel(reusableFrameImg, 20, 310) &&
                    isDarkPixel(reusableFrameImg, 220, 310) &&
                    isDarkPixel(reusableFrameImg, 120, 200) &&
                    isDarkPixel(reusableFrameImg, 120, 270);
                if (!bgDark) return false;
                int orangeHits = 0;
                for (int y = 228; y <= 243; y++) {
                    for (int x = 92; x <= 148; x += 4) {
                        if (isOrangeButtonPixel(reusableFrameImg, x, y)) orangeHits++;
                    }
                }
                matched = (orangeHits >= 50);
            } catch (Throwable ignored) {}
        }

        if (!matched) return false;
        lastDownloadClickMs = now;
        System.out.println("[WATCHDOG] Detected 'Vui lòng tải dữ liệu để chơi' screen; auto-clicking 'Tải dữ liệu' at (120, 236)...");
        try {
            dispatchPointerEvent(120, 236, "pointerPressed");
            Thread.sleep(90);
            dispatchPointerEvent(120, 236, "pointerReleased");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void runWatchdogLoop() {
        System.out.println("[BRIDGE] 24/7 Auto-Reconnect & AutoFarm Watchdog started.");
        // Fast initial check to auto-start MIDlet from MicroEmulator Launcher as soon as it loads
        for (int bootStep = 0; bootStep < 15 && running; bootStep++) {
            try {
                Thread.sleep(900);
                if (autoLaunchMidletIfNeeded() && isMidletLoaded()) {
                    break;
                }
            } catch (Throwable ignored) {}
        }

        while (running) {
            try {
                boolean midletLoadedNow = isMidletLoaded();
                Thread.sleep(midletLoadedNow ? 5000 : 2000);
                if (!running) break;

                // Ensure HTTP bridge server is always alive and listening
                if (serverThread == null || !serverThread.isAlive()) {
                    System.out.println("[WATCHDOG] HTTP Bridge server is down! Auto-restarting HTTP server...");
                    startHttpServer();
                }

                // Detect modal Swing "Unable to start MIDlet" error dialog immediately and restart JVM cleanly
                if (hasSwingStartupErrorDialog()) {
                    System.out.println("[WATCHDOG] Detected modal 'Unable to start MIDlet' dialog; scheduling clean JVM restart...");
                    scheduleCleanJvmRestart();
                    continue;
                }

                // Always ensure MIDlet is started if MicroEmulator is sitting at the Launcher screen
                if (!isMidletLoaded()) {
                    autoLaunchMidletIfNeeded();
                    continue;
                }

                // Unstick Xmap capsule wait even when AutoFarm is off (standalone "Bay Ngay")
                checkAndUnstickXmap();

                // Detect & auto-cancel a stuck native LCDUI TextBox/Form/List (e.g. accidental "Chat" box)
                if (getNonCanvasLcduiContext() != null) {
                    long nowLcdui = System.currentTimeMillis();
                    if (lcduiStuckSinceMs == 0L) {
                        lcduiStuckSinceMs = nowLcdui;
                    } else if (autoFarmActive && (nowLcdui - lcduiStuckSinceMs >= 15000L)) {
                        System.out.println("[WATCHDOG] Stuck on LCDUI screen for >15s; auto-canceling back to game Canvas.");
                        handleLcduiScreenAction(false);
                    }
                } else {
                    lcduiStuckSinceMs = 0L;
                }

                // Auto-dismiss "Đã có bản cập nhật mới" popup (click "Không") safely
                maybeAutoDismissUpdateDialog();

                // Check current status so we can auto-click "Tải dữ liệu" and auto-reconnect even before AutoFarm starts
                Map<String, Object> st = getStatus();
                boolean inGame = Boolean.TRUE.equals(st.get("in_game"));
                if (!inGame) {
                    if (maybeAutoClickDownloadDataScreen()) {
                        disconnectedSinceMs = 0L;
                        continue;
                    }
                    // Never disconnect an active resource download triggered by "Tải dữ liệu"
                    if (isDownloadGraceActive()) {
                        disconnectedSinceMs = 0L;
                        continue;
                    }
                } else {
                    everInGame = true;
                    manualAccountSwitch = false;
                    lastDownloadClickMs = 0L;
                }

                // If an explicit farmThread is currently executing travel/setup while AutoFarm is active, let it finish
                if (autoFarmActive) {
                    Thread currentFarm = farmThread;
                    if (currentFarm != null && currentFarm.isAlive()) continue;
                }

                if (!inGame) {
                    String uMem = lastLoginUser;
                    String pMem = lastLoginPass;
                    boolean hasMemCreds = (uMem != null && !uMem.isEmpty() && pMem != null && !pMem.isEmpty());
                    boolean shouldReconnect = !manualAccountSwitch && (autoFarmActive || everInGame || hasMemCreds);
                    if (!shouldReconnect) continue;

                    // Keep built-in Auto-Login (nro.e.c) and Save-Zone (nro.e.d) active while disconnected
                    // WITHOUT calling ensureModControllerInitialized() / nro.F.a() before GameScr is ready.
                    try {
                        Class<?> clsE = getGameClass("nro.e");
                        if (clsE != null) {
                            Field fC = getTypedField(clsE, "c", boolean.class);
                            if (fC != null) fC.setBoolean(null, true);
                            Field fD = getTypedField(clsE, "d", boolean.class);
                            if (fD != null) fD.setBoolean(null, true);
                        }
                    } catch (Throwable ignored) {}

                    Thread activeLogin = directLoginThread;
                    if (activeLogin != null && activeLogin.isAlive()) {
                        continue;
                    }

                    long nowDc = System.currentTimeMillis();
                    if (disconnectedSinceMs == 0L) {
                        disconnectedSinceMs = nowDc;
                        System.out.println("[WATCHDOG] Detected disconnect / maintenance screen. Waiting before auto-reconnect...");
                    }
                    long dcElapsedMs = nowDc - disconnectedSinceMs;
                    // On cold boot without in-memory creds, give boot_autologin_worker (env vars) time to login first
                    long initialWaitMs = (!everInGame && !hasMemCreds) ? 18000L : 12000L;
                    if (dcElapsedMs < initialWaitMs) {
                        continue;
                    }
                    if (!hasMemCreds && !hasSavedRmsCredentials()) {
                        continue;
                    }
                    Object serversObj = st.get("servers");
                    boolean serversReady = (serversObj instanceof Collection) && !((Collection<?>) serversObj).isEmpty();
                    if (!serversReady) {
                        continue;
                    }
                    if (lastReconnectFailMs > 0L && (nowDc - lastReconnectFailMs < 5000L)) {
                        continue;
                    }
                    long retryCooldownMs = (reconnectAttempts < 3) ? 25000L : 60000L;
                    if (lastReconnectAttemptMs == 0L || (nowDc - lastReconnectAttemptMs >= retryCooldownMs)) {
                        int targetSv = lastLoginServer;
                        if (targetSv <= 0 && (st.get("server_num") instanceof Number)) {
                            targetSv = ((Number) st.get("server_num")).intValue();
                        }
                        dismissDialog();
                        // If the user logged into another account in-game, reconnect that one, not the remembered one
                        if (hasMemCreds) {
                            String savedAcc = readSavedRmsAccount();
                            if (!savedAcc.isEmpty() && !savedAcc.equalsIgnoreCase(uMem) && hasSavedRmsCredentials()) {
                                lastLoginUser = "";
                                lastLoginPass = "";
                                hasMemCreds = false;
                            }
                        }
                        int nextAttempt = reconnectAttempts + 1;
                        System.out.println("[WATCHDOG] Auto-reconnecting after maintenance/disconnect (attempt #" + nextAttempt +
                                           ", offline=" + (dcElapsedMs / 1000L) + "s, server=" + targetSv +
                                           ", mode=" + (hasMemCreds ? "memory_creds" : "saved_rms") + ")...");
                        boolean started = hasMemCreds
                            ? directLogin(uMem, pMem, targetSv)
                            : directLogin("", "", targetSv);
                        if (started) {
                            lastReconnectAttemptMs = nowDc;
                            lastReconnectFailMs = 0L;
                            reconnectAttempts = nextAttempt;
                        } else {
                            lastReconnectFailMs = nowDc;
                        }
                    }
                    continue;
                }

                if (disconnectedSinceMs != 0L) {
                    long downSec = (System.currentTimeMillis() - disconnectedSinceMs) / 1000L;
                    System.out.println("[WATCHDOG] Reconnected to game successfully (was offline " + downSec + "s, attempts=" + reconnectAttempts + ").");
                    disconnectedSinceMs = 0L;
                    lastReconnectAttemptMs = 0L;
                    lastReconnectFailMs = 0L;
                    reconnectAttempts = 0;
                    // Return to farming map immediately after reconnect instead of waiting for stale travel cooldown
                    lastWatchdogTravelMs = 0L;
                    xmapStallMap = -1;
                    xmapStallSinceMs = 0L;
                    // Queue daily free charm check right after maintenance reconnect settles
                    freeCharmPendingAfterReconnect = true;
                    lastFreeCharmFailMs = 0L;
                    firstInGameForCharmMs = System.currentTimeMillis();
                }

                if (firstInGameForCharmMs == 0L) {
                    firstInGameForCharmMs = System.currentTimeMillis();
                }

                if (!autoFarmActive) continue;

                // Persist active server number whenever in-game so restart + maintenance reconnect hits the exact server
                if (st.get("server_num") instanceof Number) {
                    int liveSv = ((Number) st.get("server_num")).intValue();
                    if (liveSv > 0 && liveSv != lastLoginServer) {
                        lastLoginServer = liveSv;
                        saveAutoFarmState();
                    }
                }

                // Always keep Hùng Hero's built-in Auto-Login (nro.e.c) and Save-Zone (nro.e.d) active once in-game
                setModFlag("alogin", true);
                setModFlag("sz", true);
                setModFlag("checklag", true);

                // Respect active FreeCharm-Worker trip to Bà Hạt Mít (Map 42/43/44)
                if (claimingFreeCharm) {
                    if (System.currentTimeMillis() - claimingFreeCharmSinceMs < 95000L) {
                        checkAndUnstickXmap();
                        continue;
                    }
                    claimingFreeCharm = false;
                    claimingFreeCharmSinceMs = 0L;
                    System.out.println("[WATCHDOG] FreeCharm-Worker exceeded 95s safety timeout; resuming watchdog.");
                }

                // Auto-claim daily free charm at Bà Hạt Mít once per GMT+7 day (including right after maintenance)
                if (autoClaimFreeCharm && !buyingTdlt && !cleaningBag && !isFreeCharmTodayClaimed()) {
                    long nowCharm = System.currentTimeMillis();
                    boolean settled = (firstInGameForCharmMs > 0L && nowCharm - firstInGameForCharmMs >= 8000L);
                    boolean retryReady = (lastFreeCharmFailMs == 0L || nowCharm - lastFreeCharmFailMs >= 600000L);
                    if (settled && (freeCharmPendingAfterReconnect || retryReady)) {
                        if (startClaimFreeCharmWorker(false, "")) {
                            continue;
                        }
                    }
                }

                // Respect active bag-cleaning trip so watchdog never pulls the character back mid-sale
                if (cleaningBag) {
                    if (System.currentTimeMillis() - cleaningBagSinceMs < 75000L) {
                        continue;
                    }
                    cleaningBag = false;
                    cleaningBagSinceMs = 0L;
                }

                // Ensure at least one auto-attack skill is present, keep selected skill (myChar.d) inside autoSkills,
                // and unstick Auto-Pick (nro.i.m) when bag is full so Tàn Sát (nro.j.H) never freezes!
                ensureAutoSkillConfigured();
                syncSelectedSkillToAuto();
                int curBagFree = (st.get("bag_free") instanceof Number) ? ((Number) st.get("bag_free")).intValue() : -1;
                clearStuckAutoPick(curBagFree);

                // Auto-eat Đậu thần when HP < 35% or KI < 25%
                long curHp = (st.get("hp") instanceof Number) ? ((Number) st.get("hp")).longValue() : 0L;
                long curHpMax = (st.get("hp_max") instanceof Number) ? ((Number) st.get("hp_max")).longValue() : 0L;
                long curMp = (st.get("mp") instanceof Number) ? ((Number) st.get("mp")).longValue() : 0L;
                long curMpMax = (st.get("mp_max") instanceof Number) ? ((Number) st.get("mp_max")).longValue() : 0L;
                maybeEatPeaIfNeeded(curHp, curHpMax, curMp, curMpMax);

                // Auto-clean trash items every 30 minutes OR when bag has <= 1 free slot left (keeps SKH pickup room).
                // Drop ("vứt tại map") and sell ("bán tại làng") track separate failure backoffs so a failed sell never blocks drop.
                if (autoCleanBag && !buyingTdlt && curBagFree >= 0) {
                    long nowClean = System.currentTimeMillis();
                    if (lastPeriodicCleanMs == 0L) {
                        lastPeriodicCleanMs = nowClean;
                    }
                    boolean bagNearlyFull = (curBagFree <= 1);
                    boolean periodicDue = (nowClean - lastPeriodicCleanMs >= AUTO_CLEAN_INTERVAL_MS);
                    if ((bagNearlyFull || periodicDue) && (nowClean - lastCleanAttemptMs >= 45000L)) {
                        boolean dropBackoff = (lastDropFailMs > 0L) && (nowClean - lastDropFailMs < 60000L);
                        boolean sellBackoff = (lastSellFailMs > 0L) && (nowClean - lastSellFailMs < 300000L);
                        List<Integer> dropReady = dropBackoff ? Collections.<Integer>emptyList() : findTrashSlotsByAction("drop");
                        List<Integer> sellReady = sellBackoff ? Collections.<Integer>emptyList() : findTrashSlotsByAction("sell");
                        if (!dropReady.isEmpty() || !sellReady.isEmpty()) {
                            String reason = bagNearlyFull ? ("free=" + curBagFree) : "periodic=30m";
                            System.out.println("[WATCHDOG] Auto-cleaning bag (" + reason + "): drop=" + dropReady.size() + " sell=" + sellReady.size() + "...");
                            lastPeriodicCleanMs = nowClean;
                            startCleanBagWorker(false);
                            continue;
                        } else if (periodicDue && !bagNearlyFull && !dropBackoff && !sellBackoff) {
                            // No trash to clean this cycle; schedule next periodic check 30 minutes later.
                            lastPeriodicCleanMs = nowClean;
                        }
                    }
                }

                // Respect active BuyTdlt-Worker trip to Map 5 (Santa) so watchdog never pulls the character away mid-purchase
                if (buyingTdlt) {
                    if (System.currentTimeMillis() - buyingTdltSinceMs < 85000L) {
                        checkAndUnstickXmap();
                        continue;
                    }
                    buyingTdlt = false;
                    buyingTdltSinceMs = 0L;
                    System.out.println("[WATCHDOG] BuyTdlt-Worker exceeded 85s safety timeout; resuming watchdog.");
                }

                // If currently flying to Map 5 (Đảo Kame) to auto-buy TDLT from Santa via mod nro.p.B, bound wait to 20s max
                Class<?> clsP = getGameClass("nro.p");
                if (clsP != null) {
                    Field fBuyingTdlt = getTypedField(clsP, "B", boolean.class);
                    if (fBuyingTdlt != null && fBuyingTdlt.getBoolean(null)) {
                        if (isEffectiveAutoBuyTdlt()) {
                            // Prefer our confirmed BuyTdlt-Worker over mod's unconfirmed nro.p.ad()
                            fBuyingTdlt.setBoolean(null, false);
                            buyingTdltSinceMs = 0L;
                        } else {
                            checkAndUnstickXmap();
                            if (buyingTdltSinceMs == 0L) buyingTdltSinceMs = System.currentTimeMillis();
                            if (System.currentTimeMillis() - buyingTdltSinceMs < 20000L) {
                                continue;
                            } else {
                                // Safety timeout after 20s so character never gets stuck trying to reach Map 5
                                fBuyingTdlt.setBoolean(null, false);
                                Field fZ = getTypedField(clsP, "z", boolean.class);
                                if (fZ != null) fZ.setBoolean(null, false);
                                buyingTdltSinceMs = 0L;
                                stopXmap();
                                System.out.println("[WATCHDOG] Auto-buy TDLT at Map 5 timed out after 20s; resuming farm with Tàn Sát.");
                            }
                        }
                    } else if (!buyingTdlt) {
                        buyingTdltSinceMs = 0L;
                    }
                }

                // Auto-buy TDLT at Map 5 (Santa) when enabled and both buff & bag item 521 are empty
                if (isEffectiveAutoBuyTdlt() && !buyingTdlt && !cleaningBag && getActiveTdltMinutes() <= 0) {
                    int[] bTdlt = findTdltItemInBag();
                    if (bTdlt[0] < 0 || bTdlt[1] <= 0) {
                        if (startBuyTdltWorker(false)) {
                            continue;
                        }
                    }
                }

                Integer curMap = (Integer) st.get("map_id");
                Integer curZone = (Integer) st.get("zone");

                Boolean xmapRun = (Boolean) st.get("xmap_running");
                if (Boolean.TRUE.equals(xmapRun)) {
                    checkAndUnstickXmap();
                    // Detect Xmap stalled on the same map for >25s after reconnect/lag and restart route cleanly
                    if (autoFarmMap >= 0 && curMap != null && curMap.intValue() != autoFarmMap) {
                        long nowX = System.currentTimeMillis();
                        if (xmapStallMap != curMap.intValue()) {
                            xmapStallMap = curMap.intValue();
                            xmapStallSinceMs = nowX;
                        } else if (nowX - xmapStallSinceMs > 25000L) {
                            System.out.println("[WATCHDOG] Xmap stalled at map " + curMap + " for >25s (target=" + autoFarmMap + "); resetting Xmap to retry.");
                            stopXmap();
                            xmapStallMap = -1;
                            xmapStallSinceMs = 0L;
                            lastWatchdogTravelMs = 0L;
                        }
                    } else {
                        xmapStallMap = -1;
                        xmapStallSinceMs = 0L;
                    }
                    continue;
                } else {
                    xmapStallMap = -1;
                    xmapStallSinceMs = 0L;
                }

                // Check if character is dead (let Goback handle healing & returning)
                Class<?> clsF = getGameClass("nro.F");
                if (clsF != null) {
                    Method mDead = getTypedMethod(clsF, "d", true, boolean.class);
                    Boolean isDead = (mDead != null) ? (Boolean) mDead.invoke(null) : Boolean.FALSE;
                    if (Boolean.TRUE.equals(isDead)) continue;
                }

                // 1. If target map is configured and we are not there, trigger Xmap travel (with 20s cooldown on success)
                if (autoFarmMap >= 0 && (curMap == null || curMap.intValue() != autoFarmMap)) {
                    long now = System.currentTimeMillis();
                    if (now - lastWatchdogTravelMs > 20000L) {
                        System.out.println("[WATCHDOG] Character at map " + curMap + " (target=" + autoFarmMap + "). Triggering Xmap...");
                        if (travelToMap(autoFarmMap)) {
                            lastWatchdogTravelMs = now;
                            xmapStallMap = (curMap != null) ? curMap.intValue() : -1;
                            xmapStallSinceMs = now;
                        } else {
                            System.out.println("[WATCHDOG] travelToMap(" + autoFarmMap + ") did not start yet; will retry next tick.");
                        }
                    }
                    continue;
                }

                // 2. If at target map, verify target zone (only if autoFarmZone >= 0 was explicitly specified)
                if (autoFarmZone >= 0 && curZone != null && curZone.intValue() != autoFarmZone) {
                    System.out.println("[WATCHDOG] Switching zone from " + curZone + " -> " + autoFarmZone);
                    executeModAction("k" + autoFarmZone);
                    Thread.sleep(800);
                }

                // 3. Enforce exact farming mode (COMBO, Chỉ TDLT, or Chỉ Tàn Sát)
                applyFarmModeFlags(autoFarmMode);
            } catch (Throwable t) {
                logWatchdogError(t);
            }
        }
    }

    // Extract occupied item slots (for Inventory/Chest panel) and optionally append SKH entries for alerts.
    private static List<Map<String, Object>> scanItemSlots(Object[] items, String locationLabel, List<String> skhList) {
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>();
        if (items == null) return result;
        try {
            Class<?> clsCD = getGameClass("nro.cD");
            Method isSkhMeth = (clsCD != null) ? getTypedMethod(clsCD, "b", true, boolean.class, clsCD) : null;

            for (int i = 0; i < items.length; i++) {
                Object item = items[i];
                if (item == null) continue;
                Field fTpl = getTypedFieldByTypeName(item.getClass(), "a", "nro.cH");
                Object template = (fTpl != null) ? fTpl.get(item) : null;
                if (template == null) continue;

                boolean isSkh = false;
                if (isSkhMeth != null) {
                    isSkh = Boolean.TRUE.equals(isSkhMeth.invoke(null, item));
                }

                Field fTplId = getTypedField(template.getClass(), "N", short.class);
                Field fTplType = getTypedField(template.getClass(), "aJ", byte.class);
                Field fItemName = getTypedField(template.getClass(), "b", String.class);
                Field fQty = getTypedField(item.getClass(), "jt", int.class);

                int itemId = (fTplId != null) ? (fTplId.getShort(template) & 0xFFFF) : -1;
                int itemType = (fTplType != null) ? fTplType.getByte(template) : -1;
                String itemName = (fItemName != null) ? String.valueOf(fItemName.get(template)) : "Item";
                int qty = (fQty != null) ? fQty.getInt(item) : 1;
                if (qty <= 0) qty = 1;

                Field fOpts = getTypedFieldByTypeName(item.getClass(), "b", "nro.cF[]");
                Object rawOpts = (fOpts != null) ? fOpts.get(item) : null;
                StringBuilder skhDesc = new StringBuilder();
                List<String> optTexts = new ArrayList<String>();
                List<String> skhOptTexts = new ArrayList<String>();

                if (rawOpts instanceof Object[]) {
                    Object[] opts = (Object[]) rawOpts;
                    for (int j = 0; j < opts.length; j++) {
                        Object opt = opts[j];
                        if (opt == null) continue;
                        Field fOptTpl = getTypedFieldByTypeName(opt.getClass(), "a", "nro.cG");
                        Object optTpl = (fOptTpl != null) ? fOptTpl.get(opt) : null;
                        if (optTpl == null) continue;
                        Field fHq = getTypedField(optTpl.getClass(), "hQ", int.class);
                        int optId = (fHq != null) ? fHq.getInt(optTpl) : -1;
                        String formattedText = null;
                        try {
                            Method mE = getTypedMethod(opt.getClass(), "e", false, String.class);
                            Object formatted = (mE != null) ? mE.invoke(opt) : null;
                            if (formatted != null) formattedText = formatted.toString().trim();
                        } catch (Throwable ignored) {
                            Field fOptName = getTypedField(optTpl.getClass(), "b", String.class);
                            Object rawOptName = (fOptName != null) ? fOptName.get(optTpl) : null;
                            if (rawOptName != null) formattedText = rawOptName.toString().trim();
                        }
                        if (optId >= 127 && optId <= 144) {
                            isSkh = true;
                            if (formattedText != null && !formattedText.isEmpty()) {
                                if (skhDesc.length() > 0) skhDesc.append(", ");
                                skhDesc.append(formattedText);
                                skhOptTexts.add(formattedText);
                            }
                        } else if (formattedText != null && !formattedText.isEmpty() && optTexts.size() < 6) {
                            optTexts.add(formattedText);
                        }
                    }
                }

                List<String> combinedOpts = new ArrayList<String>(6);
                for (int k = 0; k < skhOptTexts.size() && combinedOpts.size() < 6; k++) {
                    combinedOpts.add(skhOptTexts.get(k));
                }
                for (int k = 0; k < optTexts.size() && combinedOpts.size() < 6; k++) {
                    combinedOpts.add(optTexts.get(k));
                }

                Map<String, Object> itemMap = new LinkedHashMap<String, Object>();
                itemMap.put("slot", i + 1);
                itemMap.put("id", itemId);
                itemMap.put("name", itemName);
                itemMap.put("type", itemType);
                itemMap.put("qty", qty);
                itemMap.put("is_skh", isSkh);
                itemMap.put("has_spl", hasStarOption(item));
                String customTrashAct = getTrashActionById(itemId);
                itemMap.put("trash_action", customTrashAct != null ? customTrashAct : "");
                itemMap.put("options", combinedOpts);
                result.add(itemMap);

                if (isSkh && skhList != null) {
                    String entry = itemName + (skhDesc.length() > 0 ? " [" + skhDesc.toString() + "]" : " [SKH]") + " (" + locationLabel + ")";
                    skhList.add(entry);
                }
            }
        } catch (Throwable ignored) {}
        return result;
    }

    // Scan an item array (bag or body) for SKH items using type-safe reflection
    private static void scanItemsForSkh(Object[] items, String locationLabel, List<String> skhList) {
        scanItemSlots(items, locationLabel, skhList);
    }

    // Get current game status & live character telemetry using type-safe field & method reflection
    public static Map<String, Object> getStatus() {
        Map<String, Object> status = new LinkedHashMap<String, Object>();
        status.put("bridge_online", true);
        status.put("midlet_loaded", isMidletLoaded());
        status.put("autofarm_active", autoFarmActive);
        status.put("autofarm_map", autoFarmMap);
        status.put("autofarm_zone", autoFarmZone);
        status.put("autofarm_mode", autoFarmMode);
        status.put("autofarm_saved", farmChoiceSaved);
        long dcSince = disconnectedSinceMs;
        status.put("reconnecting", (autoFarmActive || everInGame) && !manualAccountSwitch && dcSince > 0L);
        status.put("reconnect_attempts", reconnectAttempts);
        status.put("disconnected_sec", (dcSince > 0L) ? Math.max(0L, (System.currentTimeMillis() - dcSince) / 1000L) : 0L);
        status.put("lcdui_open", isMidletLoaded() && getNonCanvasLcduiContext() != null);
        status.put("startup_error", startupErrorDetected || hasSwingStartupErrorDialog());
        status.put("launch_in_progress", launchInProgress.get());
        status.put("download_in_progress", isDownloadGraceActive());
        status.put("manual_account_switch", manualAccountSwitch);

        // Expose active server selection & live server list from nro.ak / nro.hero68
        try {
            Class<?> clsAk = getGameClass("nro.ak");
            Class<?> clsHero = getGameClass("nro.hero68");
            if (clsAk != null) {
                Field fDn = getTypedField(clsAk, "dn", int.class);
                Field fNames = getTypedField(clsAk, "m", String[].class);
                Field fHosts = getTypedField(clsAk, "n", String[].class);
                Field fPorts = getTypedField(clsAk, "d", short[].class);
                int svIdx = (fDn != null) ? fDn.getInt(null) : -1;
                String[] names = (fNames != null) ? (String[]) fNames.get(null) : null;
                String[] hosts = (fHosts != null) ? (String[]) fHosts.get(null) : null;
                short[] ports = (fPorts != null) ? (short[]) fPorts.get(null) : null;

                status.put("server_index", svIdx);
                status.put("server_num", svIdx >= 0 ? (svIdx + 1) : 0);
                if (names != null && svIdx >= 0 && svIdx < names.length && names[svIdx] != null) {
                    status.put("server_name", names[svIdx]);
                }
                if (hosts != null && ports != null && hosts.length > 0 && ports.length > 0) {
                    int count = Math.min(hosts.length, ports.length);
                    List<Map<String, Object>> svList = new ArrayList<Map<String, Object>>(count);
                    for (int i = 0; i < count; i++) {
                        Map<String, Object> item = new LinkedHashMap<String, Object>();
                        item.put("num", i + 1);
                        item.put("name", (names != null && i < names.length && names[i] != null) ? names[i] : ("Server " + (i + 1)));
                        item.put("host", hosts[i] != null ? hosts[i] : "");
                        item.put("port", ports[i] & 0xFFFF);
                        svList.add(item);
                    }
                    status.put("servers", svList);
                }
            }
            if (clsHero != null) {
                Field fQ = getTypedField(clsHero, "Q", String.class);
                Field fBc = getTypedField(clsHero, "bC", int.class);
                if (fQ != null) {
                    Object qVal = fQ.get(null);
                    if (qVal != null) status.put("server_host", String.valueOf(qVal));
                }
                if (fBc != null) status.put("server_port", fBc.getInt(null));
            }
        } catch (Throwable ignored) {}

        int currentMapId = -1;
        int currentZoneId = -1;
        try {
            Class<?> cls_av = getGameClass("nro.av");
            if (cls_av != null) {
                Field fH = getTypedField(cls_av, "h", int.class);
                Field fJ = getTypedField(cls_av, "j", int.class);
                Field fG = getTypedField(cls_av, "g", String[].class);
                if (fH != null) currentMapId = fH.getInt(null);
                if (fJ != null) currentZoneId = fJ.getInt(null);
                String[] mapNames = (fG != null) ? (String[]) fG.get(null) : null;
                String currentMapName = (mapNames != null && currentMapId >= 0 && currentMapId < mapNames.length) ? mapNames[currentMapId] : "Unknown";
                status.put("map_id", currentMapId);
                status.put("map_name", currentMapName);
                status.put("zone", currentZoneId);
            }
        } catch (Throwable ignored) {}

        boolean inGame = false;
        try {
            Object charObj = getMyChar();
            if (charObj != null) {
                Class<?> cCls = charObj.getClass();
                Field fGu = getTypedField(cCls, "gu", String.class);
                Field fAn = getTypedField(cCls, "aN", long.class);
                Field fAz = getTypedField(cCls, "az", long.class);
                Field fAx = getTypedField(cCls, "ax", long.class);
                Field fAs = getTypedField(cCls, "as", long.class);
                Field fAq = getTypedField(cCls, "aQ", long.class);
                Field fAo = getTypedField(cCls, "aO", long.class);
                Field fAw = getTypedField(cCls, "aw", long.class);
                Field fAv = getTypedField(cCls, "av", long.class);
                Field fBq = getTypedField(cCls, "bQ", boolean.class);
                Field fGv = getTypedField(cCls, "gv", int.class);
                Field fGa = getTypedField(cCls, "gA", int.class);

                String charName = (fGu != null) ? (String) fGu.get(charObj) : "";
                long hp = (fAn != null) ? fAn.getLong(charObj) : 0L;
                long hpMax = (fAz != null) ? fAz.getLong(charObj) : 0L;
                long mp = (fAx != null) ? fAx.getLong(charObj) : 0L;
                long mpMax = (fAs != null) ? fAs.getLong(charObj) : 0L;
                long power = (fAq != null) ? fAq.getLong(charObj) : 0L;
                long potential = (fAo != null) ? fAo.getLong(charObj) : 0L;
                long damage = (fAw != null) ? fAw.getLong(charObj) : 0L;
                long gold = (fAv != null) ? fAv.getLong(charObj) : 0L;
                boolean hasPet = (fBq != null) && fBq.getBoolean(charObj);
                int cx = (fGv != null) ? fGv.getInt(charObj) : 0;
                int cy = (fGa != null) ? fGa.getInt(charObj) : 0;

                inGame = (charName != null && !charName.trim().isEmpty() && currentMapId >= 0 && hpMax > 0);
                status.put("char_name", charName != null ? charName : "");
                status.put("hp", hp);
                status.put("hp_max", hpMax);
                status.put("mp", mp);
                status.put("mp_max", mpMax);
                status.put("power", power);
                status.put("potential", potential);
                status.put("damage", damage);
                status.put("gold", gold);
                status.put("has_pet", hasPet);
                status.put("cx", cx);
                status.put("cy", cy);

                if (hasPet) {
                    try {
                        Object petObj = getMyPet();
                        if (petObj != null) {
                            Field fPetAq = getTypedField(petObj.getClass(), "aQ", long.class);
                            Field fPetAo = getTypedField(petObj.getClass(), "aO", long.class);
                            if (fPetAq != null) status.put("pet_power", fPetAq.getLong(petObj));
                            if (fPetAo != null) status.put("pet_potential", fPetAo.getLong(petObj));
                        }
                    } catch (Throwable ignored) {}
                }

                // Scan bag and body for SKH items and slot usage (only when inGame is true)
                if (inGame) {
                    List<String> skhList = new ArrayList<String>();
                    Field fBody = getTypedFieldByTypeName(cCls, "a", "nro.cD[]");
                    Object rawBody = (fBody != null) ? fBody.get(charObj) : null;
                    if (rawBody instanceof Object[]) {
                        scanItemsForSkh((Object[]) rawBody, "Đang mặc", skhList);
                    }
                    Field fBag = getTypedFieldByTypeName(cCls, "b", "nro.cD[]");
                    Object rawBag = (fBag != null) ? fBag.get(charObj) : null;
                    List<Map<String, Object>> bagItems = new ArrayList<Map<String, Object>>();
                    if (rawBag instanceof Object[]) {
                        Object[] bag = (Object[]) rawBag;
                        int used = 0;
                        for (int i = 0; i < bag.length; i++) {
                            if (bag[i] != null) used++;
                        }
                        status.put("bag_total", bag.length);
                        status.put("bag_used", used);
                        status.put("bag_free", Math.max(0, bag.length - used));
                        bagItems = scanItemSlots(bag, "Hành trang", skhList);
                    }
                    status.put("bag_items", bagItems);

                    // Read storage chest (nro.cd.c = arrItemBox) without adding old chest items to Telegram SKH alerts
                    Field fBox = getTypedFieldByTypeName(cCls, "c", "nro.cD[]");
                    Object rawBox = (fBox != null) ? fBox.get(charObj) : null;
                    List<Map<String, Object>> boxItems = new ArrayList<Map<String, Object>>();
                    if (rawBox instanceof Object[]) {
                        Object[] box = (Object[]) rawBox;
                        int boxUsed = 0;
                        for (int i = 0; i < box.length; i++) {
                            if (box[i] != null) boxUsed++;
                        }
                        status.put("box_synced", box.length > 0);
                        status.put("box_total", box.length);
                        status.put("box_used", boxUsed);
                        status.put("box_free", Math.max(0, box.length - boxUsed));
                        boxItems = scanItemSlots(box, "Rương đồ", null);
                    } else {
                        status.put("box_synced", false);
                        status.put("box_total", 0);
                        status.put("box_used", 0);
                        status.put("box_free", 0);
                    }
                    status.put("box_items", boxItems);

                    status.put("skh_count", skhList.size());
                    status.put("skh_items", skhList);

                    // Read hotbar skills (slots 1 to 10) first so we can map templateId -> hotbar slot accurately
                    List<Map<String, Object>> hotbarList = new ArrayList<Map<String, Object>>();
                    Map<Integer, Integer> templateToHotbarSlot = new HashMap<Integer, Integer>();
                    try {
                        Class<?> clsCt = getGameClass("nro.ct");
                        Class<?> clsCr = getGameClass("nro.cr");
                        if (clsCt != null && clsCr != null) {
                            Field fCs = getTypedField(clsCr, "cS", boolean.class);
                            boolean alternate = (fCs != null) && fCs.getBoolean(null);
                            Field fHotbar = getTypedFieldByTypeName(clsCt, alternate ? "c" : "d", "nro.ao[]");
                            if (fHotbar != null) {
                                Object[] hb = (Object[]) fHotbar.get(null);
                                if (hb != null) {
                                    for (int i = 0; i < hb.length; i++) {
                                        Object s = hb[i];
                                        Map<String, Object> hbMap = new LinkedHashMap<String, Object>();
                                        hbMap.put("slot", i + 1);
                                        if (s != null) {
                                            int hId = getSkillTemplateId(s);
                                            hbMap.put("id", hId);
                                            hbMap.put("name", getSkillTemplateName(s));
                                            if (hId >= 0 && !templateToHotbarSlot.containsKey(Integer.valueOf(hId))) {
                                                templateToHotbarSlot.put(Integer.valueOf(hId), Integer.valueOf(i + 1));
                                            }
                                        } else {
                                            hbMap.put("id", -1);
                                            hbMap.put("name", "Trống");
                                        }
                                        hotbarList.add(hbMap);
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                    status.put("hotbar", hotbarList);

                    // Read auto attack skill list (nro.j.a) with exact slot numbers & template IDs
                    List<String> autoSkillNames = new ArrayList<String>();
                    List<Integer> autoSkillIds = new ArrayList<Integer>();
                    Map<Integer, List<Integer>> templateToAutoSlots = new HashMap<Integer, List<Integer>>();
                    try {
                        Class<?> clsJ = getGameClass("nro.j");
                        if (clsJ != null) {
                            Field fAutoA = getTypedField(clsJ, "a", Vector.class);
                            if (fAutoA != null) {
                                Vector av = (Vector) fAutoA.get(null);
                                if (av != null) {
                                    for (int i = 0; i < av.size(); i++) {
                                        Object s = av.elementAt(i);
                                        if (s != null) {
                                            int aId = getSkillTemplateId(s);
                                            String aName = getSkillTemplateName(s);
                                            autoSkillNames.add(aName);
                                            autoSkillIds.add(Integer.valueOf(aId));
                                            if (aId >= 0) {
                                                List<Integer> slots = templateToAutoSlots.get(Integer.valueOf(aId));
                                                if (slots == null) {
                                                    slots = new ArrayList<Integer>();
                                                    templateToAutoSlots.put(Integer.valueOf(aId), slots);
                                                }
                                                slots.add(Integer.valueOf(i + 1));
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                    status.put("auto_skills", autoSkillNames);
                    status.put("auto_skill_ids", autoSkillIds);

                    // Read character learned skills (nro.ao: ef = level/point, bU = damage, ee = manaUse, ec = coolDown)
                    List<Map<String, Object>> skillList = new ArrayList<Map<String, Object>>();
                    try {
                        Field fL = getTypedFieldByTypeName(cCls, "L", "nro.cS");
                        if (fL != null) {
                            Vector learned = (Vector) fL.get(charObj);
                            if (learned != null) {
                                for (int i = 0; i < learned.size(); i++) {
                                    Object s = learned.elementAt(i);
                                    if (s != null) {
                                        Map<String, Object> skMap = new LinkedHashMap<String, Object>();
                                        int sId = getSkillTemplateId(s);
                                        String sName = getSkillTemplateName(s);
                                        Field fLevel = getTypedField(s.getClass(), "ef", int.class);
                                        Field fDmg = getTypedField(s.getClass(), "bU", int.class);
                                        Field fMana = getTypedField(s.getClass(), "ee", int.class);
                                        Field fCd = getTypedField(s.getClass(), "ec", int.class);
                                        int lvl = (fLevel != null) ? fLevel.getInt(s) : 0;
                                        int dmg = (fDmg != null) ? fDmg.getInt(s) : 0;
                                        int mana = (fMana != null) ? fMana.getInt(s) : 0;
                                        int cdMs = (fCd != null) ? fCd.getInt(s) : 0;
                                        Integer hbSlot = templateToHotbarSlot.get(Integer.valueOf(sId));
                                        List<Integer> aSlots = templateToAutoSlots.get(Integer.valueOf(sId));
                                        skMap.put("index", i + 1);
                                        skMap.put("hotbar_slot", hbSlot != null ? hbSlot.intValue() : -1);
                                        skMap.put("id", sId);
                                        skMap.put("name", sName);
                                        skMap.put("point", lvl);
                                        skMap.put("damage", dmg);
                                        skMap.put("mana_use", mana);
                                        skMap.put("cooldown_ms", cdMs);
                                        skMap.put("is_melee", isBasicMeleeSkill(s));
                                        skMap.put("is_auto", aSlots != null && !aSlots.isEmpty());
                                        skMap.put("auto_slots", aSlots != null ? aSlots : new ArrayList<Integer>());
                                        skillList.add(skMap);
                                    }
                                }
                            }
                        }
                    } catch (Throwable t) {
                        System.out.println("[BRIDGE] Error reading character skills: " + t);
                    }
                    status.put("skills", skillList);

                    // Expose currently selected skill (myChar.d) so UI can confirm exact skill in use
                    try {
                        Field fCharSk = getTypedFieldByTypeName(cCls, "d", "nro.ao");
                        Object selSk = (fCharSk != null) ? fCharSk.get(charObj) : null;
                        status.put("selected_skill_id", selSk != null ? getSkillTemplateId(selSk) : -1);
                        status.put("selected_skill_name", selSk != null ? getSkillTemplateName(selSk) : "");
                    } catch (Throwable ignored) {}
                    try {
                        Class<?> clsI = getGameClass("nro.i");
                        Field fIm = (clsI != null) ? getTypedField(clsI, "m", boolean.class) : null;
                        status.put("auto_pick_stuck", (fIm != null) && fIm.getBoolean(null));
                    } catch (Throwable ignored) {}
                    status.put("farm_fallback_active", farmFallbackActive);
                    status.put("auto_buy_tdlt", isEffectiveAutoBuyTdlt());
                    status.put("auto_buy_tdlt_pref", getAutoBuyTdltPrefString());
                    status.put("tdlt_buy_qty", tdltBuyQty);
                    status.put("buying_tdlt", buyingTdlt);
                    status.put("tdlt_minutes", Math.max(0, getActiveTdltMinutes()));
                    status.put("last_tdlt_status", lastTdltStatus != null ? lastTdltStatus : "");
                    status.put("auto_claim_free_charm", autoClaimFreeCharm);
                    status.put("claiming_free_charm", claimingFreeCharm);
                    status.put("free_charm_keywords", freeCharmKeywords != null ? freeCharmKeywords : "");
                    status.put("free_charm_last_day", isFreeCharmTodayClaimed() ? getTodayVnDate() : "");
                    status.put("free_charm_claimed_today", isFreeCharmTodayClaimed());
                    status.put("last_free_charm_status", lastFreeCharmStatus != null ? lastFreeCharmStatus : "");
                    status.put("auto_clean_bag", autoCleanBag);
                    status.put("cleaning_bag", cleaningBag);
                    status.put("bag_cleaned_count", bagCleanedCount);
                    status.put("last_clean_status", lastCleanStatus != null ? lastCleanStatus : "");
                    status.put("trash_items", getTrashListAsList());
                }
            }
        } catch (Throwable t) {
            System.out.println("[BRIDGE] getStatus char telemetry error: " + t);
        }

        status.put("in_game", inGame);

        // Only read mod classes (nro.F, nro.f, nro.p, nro.j, etc.) when inGame is true so we never trigger <clinit> before GameScr is ready!
        String[] trackedFlags = new String[]{"ts", "tdlt", "gb", "anhat", "locdo", "xdh", "annguoi", "alogin", "sz", "kvt", "nb", "cflag"};
        if (inGame) {
            try {
                Class<?> cls_f = getGameClass("nro.f");
                if (cls_f != null) {
                    Field fE = getTypedField(cls_f, "e", boolean.class);
                    Field fL = getTypedField(cls_f, "l", int.class);
                    if (fE != null) status.put("xmap_running", fE.getBoolean(null));
                    if (fL != null) status.put("target_map", fL.getInt(null));
                }
            } catch (Throwable ignored) {}

            for (int i = 0; i < trackedFlags.length; i++) {
                String fName = trackedFlags[i];
                Boolean val = getModFlag(fName);
                status.put("mod_" + fName, Boolean.TRUE.equals(val));
            }

            // Read Xmap internal guard flags for live diagnostics
            try {
                Map<String, Object> xdbg = new LinkedHashMap<String, Object>();
                Class<?> cls_f = getGameClass("nro.f");
                if (cls_f != null) {
                    Field fE = getTypedField(cls_f, "e", boolean.class);
                    Field fG = getTypedField(cls_f, "g", boolean.class);
                    Field fH = getTypedField(cls_f, "h", boolean.class);
                    Field fL = getTypedField(cls_f, "l", int.class);
                    Field fC = getTypedField(cls_f, "c", long.class);
                    Field fB = getTypedField(cls_f, "b", long.class);
                    Field fMap = getTypedFieldByTypeName(cls_f, "a", "java.util.Hashtable");
                    int targetId = (fL != null) ? fL.getInt(null) : -1;
                    if (fE != null) xdbg.put("f_e", fE.getBoolean(null));
                    if (fG != null) xdbg.put("f_g", fG.getBoolean(null));
                    if (fH != null) xdbg.put("f_h", fH.getBoolean(null));
                    xdbg.put("f_l", targetId);
                    if (fC != null) xdbg.put("f_c_delta", fC.getLong(null) - System.currentTimeMillis());
                    if (fB != null) xdbg.put("f_b_delta", fB.getLong(null) - System.currentTimeMillis());
                    if (fMap != null) {
                        Object tbl = fMap.get(null);
                        if (tbl instanceof Hashtable) {
                            Object edges = ((Hashtable) tbl).get(Integer.valueOf(currentMapId));
                            xdbg.put("edges_count", (edges instanceof Vector) ? ((Vector) edges).size() : 0);
                            if (edges instanceof Vector) {
                                Vector ev = (Vector) edges;
                                List<Integer> nextIds = new ArrayList<Integer>(ev.size());
                                for (int ei = 0; ei < ev.size(); ei++) {
                                    Object kObj = ev.elementAt(ei);
                                    if (kObj != null) {
                                        Field fBg = getTypedField(kObj.getClass(), "bg", int.class);
                                        if (fBg != null) nextIds.add(fBg.getInt(kObj));
                                    }
                                }
                                xdbg.put("edge_targets", nextIds);
                            }
                        }
                    }
                    if (targetId >= 0) {
                        Method mPath = getTypedMethod(cls_f, "a", true, int[].class, int.class);
                        if (mPath != null) {
                            int[] p = (int[]) mPath.invoke(null, targetId);
                            if (p != null) {
                                List<Integer> pl = new ArrayList<Integer>(p.length);
                                for (int pi = 0; pi < p.length; pi++) pl.add(p[pi]);
                                xdbg.put("path", pl);
                            } else {
                                xdbg.put("path", null);
                            }
                        }
                    }
                }
                Class<?> clsF = getGameClass("nro.F");
                if (clsF != null) {
                    Field fFc = getTypedField(clsF, "c", byte.class);
                    Field fFy = getTypedField(clsF, "y", byte.class);
                    Field fFJ = getTypedField(clsF, "J", long.class);
                    Method mDead = getTypedMethod(clsF, "d", true, boolean.class);
                    if (fFc != null) xdbg.put("F_c", (int) fFc.getByte(null));
                    if (fFy != null) xdbg.put("F_y", (int) fFy.getByte(null));
                    if (fFJ != null) xdbg.put("F_J", fFJ.getLong(null));
                    if (mDead != null) xdbg.put("F_dead", Boolean.TRUE.equals(mDead.invoke(null)));
                }
                Class<?> clsCd = getGameClass("nro.cd");
                if (clsCd != null) {
                    Field fCf = getTypedField(clsCd, "cf", boolean.class);
                    Field fBa = getTypedField(clsCd, "ba", boolean.class);
                    if (fCf != null) xdbg.put("cd_cf", fCf.getBoolean(null));
                    if (fBa != null) xdbg.put("cd_ba", fBa.getBoolean(null));
                }
                Class<?> clsCi = getGameClass("nro.ci");
                if (clsCi != null) {
                    Field fBk = getTypedField(clsCi, "bk", boolean.class);
                    if (fBk != null) xdbg.put("ci_bk", fBk.getBoolean(null));
                }
                Class<?> clsAv = getGameClass("nro.av");
                if (clsAv != null) {
                    Field fW = getTypedFieldByTypeName(clsAv, "w", "nro.cS");
                    if (fW != null) {
                        Object wObj = fW.get(null);
                        if (wObj instanceof Vector) {
                            Vector wv = (Vector) wObj;
                            xdbg.put("wp_count", wv.size());
                            List<String> wpNames = new ArrayList<String>(wv.size());
                            for (int wi = 0; wi < wv.size(); wi++) {
                                Object wp = wv.elementAt(wi);
                                if (wp != null) {
                                    Field fAd = getTypedFieldByTypeName(wp.getClass(), "a", "nro.ad");
                                    Object ad = (fAd != null) ? fAd.get(wp) : null;
                                    if (ad != null) {
                                        Field fLines = getTypedField(ad.getClass(), "l", String[].class);
                                        if (fLines != null) {
                                            Object lVal = fLines.get(ad);
                                            if (lVal instanceof String[]) {
                                                String[] arr = (String[]) lVal;
                                                StringBuilder sb = new StringBuilder();
                                                for (int li = 0; li < arr.length; li++) {
                                                    if (arr[li] != null) {
                                                        if (sb.length() > 0) sb.append(" ");
                                                        sb.append(arr[li]);
                                                    }
                                                }
                                                if (sb.length() > 0) wpNames.add(sb.toString().trim());
                                            }
                                        }
                                    }
                                }
                            }
                            xdbg.put("wp_names", wpNames);
                        }
                    }
                }
                Class<?> clsCdChar = getGameClass("nro.cd");
                Object mc = getMyChar();
                if (clsCdChar != null && mc != null) {
                    Field fMove = getTypedFieldByTypeName(clsCdChar, "a", "nro.cQ");
                    if (fMove != null) xdbg.put("has_move_target", fMove.get(mc) != null);
                }
                Class<?> clsQ = getGameClass("nro.Q");
                if (clsQ != null) {
                    Field fAn = getTypedField(clsQ, "an", boolean.class);
                    if (fAn != null) xdbg.put("Q_an", fAn.getBoolean(null));
                }
                Class<?> clsCr = getGameClass("nro.cr");
                if (clsCr != null) {
                    Field fDlg = getTypedFieldByTypeName(clsCr, "a", "nro.bE");
                    if (fDlg != null) xdbg.put("has_dlg", fDlg.get(null) != null);
                }
                status.put("xmap_debug", xdbg);
            } catch (Throwable t) {
                Map<String, Object> errMap = new LinkedHashMap<String, Object>();
                errMap.put("error", String.valueOf(t));
                status.put("xmap_debug", errMap);
            }

            try {
                Class<?> clsCt = getGameClass("nro.ct");
                if (clsCt != null) {
                    Field fCt = getTypedField(clsCt, "cT", boolean.class);
                    if (fCt != null) status.put("ingame_tdlt", fCt.getBoolean(null));
                }
                Class<?> clsP = getGameClass("nro.p");
                if (clsP != null) {
                    Method mB = getTypedMethod(clsP, "b", true, int.class);
                    Object mins = (mB != null) ? mB.invoke(null) : null;
                    if (mins instanceof Number) status.put("tdlt_minutes", ((Number) mins).intValue());
                }
            } catch (Throwable ignored) {}
        } else {
            status.put("xmap_running", false);
            status.put("target_map", -1);
            for (int i = 0; i < trackedFlags.length; i++) {
                status.put("mod_" + trackedFlags[i], false);
            }
            status.put("ingame_tdlt", false);
            status.put("tdlt_minutes", -1);
        }

        return status;
    }

    private static synchronized void startHttpServer() {
        if (serverThread != null && serverThread.isAlive()) return;
        serverThread = new Thread(
            new GameBridgeAgent(TASK_HTTP_SERVER, null, null, null, 0, false, null, -1, null),
            "NRO-Bridge-Server"
        );
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private static void runHttpServerLoop() {
        int retryCount = 0;
        while (running) {
            ServerSocket serverSocket = null;
            try {
                serverSocket = new ServerSocket();
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), serverPort), 50);
                activeServerSocket = serverSocket;
                System.out.println("[BRIDGE] HTTP Bridge server listening on 127.0.0.1:" + serverPort);
                retryCount = 0;

                while (running) {
                    Socket socket = null;
                    try {
                        socket = serverSocket.accept();
                        socket.setSoTimeout(10000);
                        socket.setTcpNoDelay(true);
                        getHttpExecutor().execute(
                            new GameBridgeAgent(TASK_HANDLE_CLIENT, socket, null, null, 0, false, null, -1, null)
                        );
                        socket = null;
                    } catch (Throwable clientErr) {
                        if (socket != null) {
                            try { socket.close(); } catch (Throwable ignored) {}
                        }
                        if (!running) break;
                        try { Thread.sleep(50); } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable t) {
                if (running) {
                    System.out.println("[BRIDGE] Server socket error on port " + serverPort + ": " + t);
                }
                retryCount++;
            } finally {
                activeServerSocket = null;
                if (serverSocket != null && !serverSocket.isClosed()) {
                    try { serverSocket.close(); } catch (Throwable ignored) {}
                }
            }
            if (running) {
                try {
                    long waitMs = Math.min(1000L * retryCount, 4000L);
                    if (waitMs < 500L) waitMs = 500L;
                    Thread.sleep(waitMs);
                } catch (Throwable ignored) {}
            }
        }
    }

    private static String readHttpLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        int count = 0;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                if (count < MAX_HTTP_LINE_BYTES) {
                    baos.write(b);
                    count++;
                }
            }
        }
        if (b == -1 && baos.size() == 0) {
            return null;
        }
        return new String(baos.toByteArray(), "UTF-8");
    }

    private static String httpReasonPhrase(int statusCode) {
        switch (statusCode) {
            case 200: return "OK";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 404: return "Not Found";
            case 413: return "Payload Too Large";
            case 500: return "Internal Server Error";
            case 503: return "Service Unavailable";
            default: return "OK";
        }
    }

    private static String connectionHeaderBlock(boolean keepAlive) {
        if (keepAlive) {
            return "Connection: keep-alive\r\nKeep-Alive: timeout=15, max=500\r\n\r\n";
        }
        return "Connection: close\r\n\r\n";
    }

    private static void writeJsonResponse(OutputStream out, int statusCode, String jsonResp, boolean keepAlive) throws IOException {
        byte[] respBytes = jsonResp.getBytes("UTF-8");
        String header = "HTTP/1.1 " + statusCode + " " + httpReasonPhrase(statusCode) + "\r\n" +
                        "Content-Type: application/json; charset=UTF-8\r\n" +
                        "Content-Length: " + respBytes.length + "\r\n" +
                        "Cache-Control: no-store, no-cache\r\n" +
                        connectionHeaderBlock(keepAlive);
        out.write(header.getBytes("UTF-8"));
        out.write(respBytes);
        out.flush();
    }

    private static int parseCoordParam(Map<String, String> params, String key, int defVal) {
        String raw = params.get(key);
        if (raw == null) return defVal;
        try {
            float v = Float.parseFloat(raw.trim());
            if (Float.isNaN(v) || Float.isInfinite(v)) return defVal;
            return Math.round(v);
        } catch (Throwable ignored) {
            return defVal;
        }
    }

    private static void handleClient(Socket socket) {
        OutputStream out = null;
        try {
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 4096);
            out = socket.getOutputStream();

            for (int reqNum = 0; reqNum < 500 && running; reqNum++) {
                boolean responseSent = false;
                boolean keepAlive = false;
                try {
                    socket.setSoTimeout(reqNum == 0 ? 10000 : 15000);
                    String reqLine;
                    try {
                        reqLine = readHttpLine(in);
                    } catch (SocketTimeoutException ste) {
                        break;
                    }
                    if (reqLine == null || reqLine.trim().isEmpty()) {
                        break;
                    }

                    String[] reqParts = reqLine.split(" ");
                    String fullPath = reqParts.length > 1 ? reqParts[1] : "/";

                    // Read headers (bounded count) to get exact byte Content-Length and Connection persistence
                    int contentLength = 0;
                    boolean invalidContentLength = false;
                    String line;
                    int headerCount = 0;
                    while ((line = readHttpLine(in)) != null && !line.isEmpty()) {
                        headerCount++;
                        if (headerCount > MAX_HTTP_HEADER_LINES) {
                            writeJsonResponse(out, 400, "{\"status\": \"error\", \"error\": \"Too many HTTP headers\"}", false);
                            responseSent = true;
                            return;
                        }
                        String lowerLine = line.toLowerCase(Locale.ROOT);
                        if (lowerLine.startsWith("content-length:")) {
                            try {
                                contentLength = Integer.parseInt(line.substring(15).trim());
                                if (contentLength < 0) invalidContentLength = true;
                            } catch (Throwable ignored) {
                                invalidContentLength = true;
                            }
                        } else if (lowerLine.startsWith("connection:")) {
                            String connVal = lowerLine.substring(11).trim();
                            if (connVal.indexOf("close") >= 0) {
                                keepAlive = false;
                            } else if (connVal.indexOf("keep-alive") >= 0) {
                                keepAlive = true;
                            }
                        }
                    }

                    if (invalidContentLength) {
                        writeJsonResponse(out, 400, "{\"status\": \"error\", \"error\": \"Invalid Content-Length\"}", false);
                        responseSent = true;
                        return;
                    }
                    if (contentLength > MAX_HTTP_BODY_BYTES) {
                        writeJsonResponse(out, 413, "{\"status\": \"error\", \"error\": \"Request body too large\"}", false);
                        responseSent = true;
                        return;
                    }

                    String body = "";
                    if (contentLength > 0) {
                        byte[] buf = new byte[contentLength];
                        int read = 0;
                        while (read < contentLength) {
                            int r = in.read(buf, read, contentLength - read);
                            if (r < 0) break;
                            read += r;
                        }
                        body = new String(buf, 0, read, "UTF-8");
                    }

                    String path = fullPath;
                    String query = "";
                    int qIdx = fullPath.indexOf("?");
                    if (qIdx != -1) {
                        path = fullPath.substring(0, qIdx);
                        query = fullPath.substring(qIdx + 1);
                    }

                    Map<String, String> params = parseQuery(query);
                    if (!body.isEmpty() && body.contains("=")) {
                        params.putAll(parseQuery(body));
                    }

                    String jsonResp = "{}";
                    int statusCode = 200;

                    if (path.equals("/api/game/status")) {
                        jsonResp = toJson(getStatus());
                    } else if (path.equals("/api/game/auto_launch")) {
                        boolean ok = autoLaunchMidletIfNeeded();
                        jsonResp = "{\"status\": \"ok\", \"midlet_loaded\": " + isMidletLoaded() +
                                   ", \"launched\": " + ok +
                                   ", \"launch_in_progress\": " + launchInProgress.get() +
                                   ", \"startup_error\": " + (startupErrorDetected || hasSwingStartupErrorDialog()) +
                                   ", \"restarting_jvm\": " + jvmRestartScheduled.get() + "}";
                    } else if (path.equals("/api/game/input_key")) {
                        String k = params.get("key");
                        boolean ok = sendKey(k);
                        if (ok) {
                            jsonResp = "{\"status\": \"ok\", \"key\": \"" + escapeJson(k) + "\"}";
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Could not dispatch key\"}";
                        }
                    } else if (path.equals("/api/game/input_key_down")) {
                        String k = params.get("key");
                        boolean ok = sendKeyDown(k);
                        if (ok) {
                            jsonResp = "{\"status\": \"ok\", \"key\": \"" + escapeJson(k) + "\"}";
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Could not dispatch key_down\"}";
                        }
                    } else if (path.equals("/api/game/input_key_up")) {
                        String k = params.get("key");
                        boolean ok = sendKeyUp(k);
                        if (ok) {
                            jsonResp = "{\"status\": \"ok\", \"key\": \"" + escapeJson(k) + "\"}";
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Could not dispatch key_up\"}";
                        }
                    } else if (path.equals("/api/game/input_click")) {
                        int x = parseCoordParam(params, "x", 120);
                        int y = parseCoordParam(params, "y", 180);
                        boolean ok = sendPointerClick(x, y);
                        if (ok) {
                            jsonResp = "{\"status\": \"ok\", \"x\": " + x + ", \"y\": " + y + "}";
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Could not dispatch click\"}";
                        }
                    } else if (path.equals("/api/game/input_pointer_down")) {
                        int x = parseCoordParam(params, "x", 120);
                        int y = parseCoordParam(params, "y", 180);
                        boolean ok = sendPointerDown(x, y);
                        if (ok) {
                            jsonResp = "{\"status\": \"ok\", \"x\": " + x + ", \"y\": " + y + "}";
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Could not dispatch pointer_down\"}";
                        }
                    } else if (path.equals("/api/game/input_pointer_drag")) {
                        int x = parseCoordParam(params, "x", 120);
                        int y = parseCoordParam(params, "y", 180);
                        boolean ok = sendPointerDrag(x, y);
                        if (ok) {
                            jsonResp = "{\"status\": \"ok\", \"x\": " + x + ", \"y\": " + y + "}";
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Could not dispatch pointer_drag\"}";
                        }
                    } else if (path.equals("/api/game/input_pointer_up")) {
                        int x = parseCoordParam(params, "x", 120);
                        int y = parseCoordParam(params, "y", 180);
                        boolean ok = sendPointerUp(x, y);
                        if (ok) {
                            jsonResp = "{\"status\": \"ok\", \"x\": " + x + ", \"y\": " + y + "}";
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Could not dispatch pointer_up\"}";
                        }
                    } else if (path.equals("/api/game/input_release_all")) {
                        releaseAllInputs();
                        jsonResp = "{\"status\": \"ok\"}";
                    } else if (path.equals("/api/game/input_text")) {
                        String txt = params.get("text") != null ? params.get("text") : "";
                        String fieldHint = params.get("field");
                        String submit = params.get("submit");
                        boolean ok = sendTextInput(txt, fieldHint, submit);
                        if (ok) {
                            jsonResp = "{\"status\": \"ok\"}";
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"No active text field found\"}";
                        }
                    } else if (path.equals("/api/game/clear_text")) {
                        boolean ok = clearActiveText();
                        if (ok) {
                            jsonResp = "{\"status\": \"ok\", \"cleared\": true}";
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"cleared\": false, \"error\": \"No active text field found\"}";
                        }
                    } else if (path.equals("/api/game/open_account_dialog")) {
                        boolean ok = openAccountDialog();
                        if (ok) {
                            jsonResp = "{\"status\": \"ok\"}";
                        } else {
                            statusCode = 500;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Could not open LoginScr\"}";
                        }
                    } else if (path.equals("/api/game/xmap")) {
                        String mapStr = params.get("map");
                        if (mapStr != null && !mapStr.trim().isEmpty()) {
                            try {
                                int mapId = Integer.parseInt(mapStr.trim());
                                if (autoFarmActive) {
                                    autoFarmMap = mapId;
                                    saveAutoFarmState();
                                }
                                boolean ok = travelToMap(mapId);
                                if (ok) {
                                    lastWatchdogTravelMs = System.currentTimeMillis();
                                    jsonResp = "{\"status\": \"ok\", \"map\": " + mapId + "}";
                                } else {
                                    String errMsg = (lastXmapError != null && !lastXmapError.isEmpty()) ? lastXmapError : "Could not trigger Xmap";
                                    jsonResp = "{\"status\": \"error\", \"error\": \"" + escapeJson(errMsg) + "\", \"map\": " + mapId + "}";
                                }
                            } catch (NumberFormatException nfe) {
                                statusCode = 400;
                                jsonResp = "{\"status\": \"error\", \"error\": \"Invalid map parameter: " + escapeJson(mapStr) + "\"}";
                            }
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Missing map parameter\"}";
                        }
                    } else if (path.equals("/api/game/stop_xmap")) {
                        boolean ok = stopXmap();
                        jsonResp = "{\"status\": \"" + (ok ? "ok" : "error") + "\"}";
                    } else if (path.equals("/api/game/anti_stuck")) {
                        releaseAllInputs();
                        autoLaunchMidletIfNeeded();
                        stopXmap();
                        dismissDialog();
                        try {
                            Class<?> clsQ = getGameClass("nro.Q");
                            if (clsQ != null) {
                                Method mBo = getTypedMethod(clsQ, "bo", true, void.class);
                                if (mBo != null) mBo.invoke(null);
                            }
                            Class<?> clsBR = getGameClass("nro.bR");
                            if (clsBR != null) {
                                Field fStaticChat = getTypedFieldByTypeName(clsBR, "a", "nro.bR");
                                Object chatInst = (fStaticChat != null) ? fStaticChat.get(null) : null;
                                if (chatInst != null) {
                                    Field fShow = getTypedField(clsBR, "bf", boolean.class);
                                    if (fShow != null) fShow.setBoolean(chatInst, false);
                                }
                            }
                            Class<?> clsI = getGameClass("nro.i");
                            if (clsI != null) {
                                Field fIm = getTypedField(clsI, "m", boolean.class);
                                if (fIm != null) fIm.setBoolean(null, false);
                            }
                        } catch (Throwable ignored) {}
                        repaintDisplay();
                        jsonResp = "{\"status\": \"ok\"}";
                    } else if (path.equals("/api/game/dismiss_dialog")) {
                        dismissDialog();
                        jsonResp = "{\"status\": \"ok\"}";
                    } else if (path.equals("/api/game/cmd")) {
                        String cmd = params.get("cmd");
                        if (cmd != null && !cmd.trim().isEmpty()) {
                            String[] subCmds = cmd.split("[,;]");
                            boolean anyExecuted = false;
                            boolean anyNonEmpty = false;
                            for (String sc : subCmds) {
                                sc = sc.trim();
                                if (!sc.isEmpty()) {
                                    anyNonEmpty = true;
                                    if (executeChatCmd(sc)) {
                                        anyExecuted = true;
                                    }
                                    try { Thread.sleep(80); } catch (Throwable ignored) {}
                                }
                            }
                            if (!anyNonEmpty) {
                                statusCode = 400;
                                jsonResp = "{\"status\": \"error\", \"error\": \"Missing cmd parameter\"}";
                            } else if (anyExecuted) {
                                jsonResp = "{\"status\": \"ok\", \"cmd\": \"" + escapeJson(cmd) + "\"}";
                            } else {
                                statusCode = 503;
                                jsonResp = "{\"status\": \"error\", \"error\": \"Game not ready for command\", \"cmd\": \"" + escapeJson(cmd) + "\"}";
                            }
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Missing cmd parameter\"}";
                        }
                    } else if (path.equals("/api/game/mod_action")) {
                        String cmd = params.get("cmd");
                        if (cmd != null && !cmd.trim().isEmpty()) {
                            String[] actions = cmd.split("[,;]");
                            String failedAction = null;
                            boolean anyNonEmpty = false;
                            for (String action : actions) {
                                action = action.trim();
                                if (!action.isEmpty()) {
                                    anyNonEmpty = true;
                                    if (!executeModAction(action)) {
                                        failedAction = action;
                                        break;
                                    }
                                }
                            }
                            if (!anyNonEmpty) {
                                statusCode = 400;
                                jsonResp = "{\"status\": \"error\", \"error\": \"Missing cmd parameter\"}";
                            } else if (failedAction == null) {
                                jsonResp = "{\"status\": \"ok\", \"cmd\": \"" + escapeJson(cmd) + "\"}";
                            } else {
                                statusCode = 400;
                                jsonResp = "{\"status\": \"error\", \"error\": \"Unsupported mod action: " + escapeJson(failedAction) + "\"}";
                            }
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Missing cmd parameter\"}";
                        }
                    } else if (path.equals("/api/game/configure_punch")) {
                        int skillNumber = configurePunchSkill();
                        if (skillNumber <= 0) skillNumber = 1;
                        jsonResp = "{\"status\": \"ok\", \"skill\": " + skillNumber + "}";
                    } else if (path.equals("/api/game/assign_skill")) {
                        String idStr = params.get("id");
                        String modeStr = params.get("mode");
                        String slotStr = params.get("slot");
                        if (idStr == null || idStr.trim().isEmpty()) {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Missing skill id\"}";
                        } else {
                            try {
                                int skillId = Integer.parseInt(idStr.trim());
                                int slotNum = 1;
                                if (slotStr != null && !slotStr.trim().isEmpty()) {
                                    slotNum = Integer.parseInt(slotStr.trim());
                                }
                                String modeVal = (modeStr != null && !modeStr.trim().isEmpty()) ? modeStr.trim() : "toggle";
                                boolean ok = assignAutoSkill(skillId, modeVal, slotNum);
                                if (ok) {
                                    jsonResp = "{\"status\": \"ok\", \"id\": " + skillId + ", \"mode\": \"" + escapeJson(modeVal) + "\", \"slot\": " + slotNum + "}";
                                } else {
                                    statusCode = 400;
                                    String errMsg = (lastSkillError != null && !lastSkillError.isEmpty()) ? lastSkillError : "Could not assign skill";
                                    jsonResp = "{\"status\": \"error\", \"error\": \"" + escapeJson(errMsg) + "\"}";
                                }
                            } catch (NumberFormatException nfe) {
                                statusCode = 400;
                                jsonResp = "{\"status\": \"error\", \"error\": \"Invalid skill id or slot\"}";
                            }
                        }
                    } else if (path.equals("/api/game/clean_bag")) {
                        boolean started = startCleanBagWorker(true);
                        if (started) {
                            jsonResp = "{\"status\": \"ok\", \"cleaning\": true, \"message\": \"" + escapeJson(lastCleanStatus) + "\"}";
                        } else {
                            jsonResp = "{\"status\": \"empty\", \"cleaning\": false, \"message\": \"" + escapeJson(lastCleanStatus) + "\"}";
                        }
                    } else if (path.equals("/api/game/set_auto_clean")) {
                        String enStr = params.get("enabled");
                        boolean enabled = !"false".equalsIgnoreCase(enStr) && !"0".equals(enStr);
                        autoCleanBag = enabled;
                        saveAutoFarmState();
                        setModFlag("locdo", !enabled && autoFarmActive);
                        jsonResp = "{\"status\": \"ok\", \"auto_clean_bag\": " + autoCleanBag + "}";
                    } else if (path.equals("/api/game/set_auto_buy_tdlt")) {
                        String prefStr = params.get("enabled");
                        if (prefStr != null && !prefStr.trim().isEmpty()) {
                            String ps = prefStr.trim().toLowerCase(Locale.ROOT);
                            if ("on".equals(ps) || "true".equals(ps) || "1".equals(ps)) {
                                autoBuyTdltPref = Boolean.TRUE;
                                lastTdltBuyFailMs = 0L;
                            } else if ("off".equals(ps) || "false".equals(ps) || "0".equals(ps)) {
                                autoBuyTdltPref = Boolean.FALSE;
                            } else {
                                autoBuyTdltPref = null;
                                lastTdltBuyFailMs = 0L;
                            }
                        }
                        String qtyStr = params.get("qty");
                        if (qtyStr != null && !qtyStr.trim().isEmpty()) {
                            try {
                                int q = Integer.parseInt(qtyStr.trim());
                                tdltBuyQty = Math.max(1, Math.min(20, q));
                            } catch (NumberFormatException nfe) {
                                statusCode = 400;
                                jsonResp = "{\"status\": \"error\", \"error\": \"Invalid qty parameter\"}";
                                writeJsonResponse(out, statusCode, jsonResp, keepAlive);
                                responseSent = true;
                                if (!keepAlive) break;
                                continue;
                            }
                        }
                        saveAutoFarmState();
                        jsonResp = "{\"status\": \"ok\", \"auto_buy_tdlt\": " + isEffectiveAutoBuyTdlt() +
                                   ", \"auto_buy_tdlt_pref\": \"" + escapeJson(getAutoBuyTdltPrefString()) +
                                   "\", \"tdlt_buy_qty\": " + tdltBuyQty + "}";
                    } else if (path.equals("/api/game/buy_tdlt")) {
                        String qtyStr = params.get("qty");
                        if (qtyStr != null && !qtyStr.trim().isEmpty()) {
                            try {
                                int q = Integer.parseInt(qtyStr.trim());
                                tdltBuyQty = Math.max(1, Math.min(20, q));
                                saveAutoFarmState();
                            } catch (NumberFormatException ignored) {}
                        }
                        boolean started = startBuyTdltWorker(true);
                        if (started) {
                            jsonResp = "{\"status\": \"ok\", \"buying\": true, \"message\": \"" + escapeJson(lastTdltStatus) + "\"}";
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"buying\": false, \"error\": \"" + escapeJson(lastTdltStatus) + "\"}";
                        }
                    } else if (path.equals("/api/game/set_auto_claim_free_charm")) {
                        String enStr = params.get("enabled");
                        if (enStr != null && !enStr.trim().isEmpty()) {
                            String es = enStr.trim().toLowerCase(Locale.ROOT);
                            if ("0".equals(es) || "false".equals(es) || "off".equals(es)) {
                                autoClaimFreeCharm = false;
                            } else if ("1".equals(es) || "true".equals(es) || "on".equals(es)) {
                                autoClaimFreeCharm = true;
                                lastFreeCharmFailMs = 0L;
                            }
                        }
                        if (params.containsKey("keywords")) {
                            freeCharmKeywords = sanitizeFreeCharmKeywords(params.get("keywords"));
                            lastFreeCharmFailMs = 0L;
                        }
                        saveAutoFarmState();
                        jsonResp = "{\"status\": \"ok\", \"auto_claim_free_charm\": " + autoClaimFreeCharm +
                                   ", \"free_charm_keywords\": \"" + escapeJson(freeCharmKeywords) +
                                   "\", \"free_charm_last_day\": \"" + (isFreeCharmTodayClaimed() ? getTodayVnDate() : "") +
                                   "\", \"free_charm_claimed_today\": " + isFreeCharmTodayClaimed() + "}";
                    } else if (path.equals("/api/game/claim_free_charm")) {
                        String kwOverride = params.get("keywords");
                        boolean started = startClaimFreeCharmWorker(true, kwOverride != null ? kwOverride : "");
                        if (started) {
                            jsonResp = "{\"status\": \"ok\", \"claiming\": true, \"message\": \"" + escapeJson(lastFreeCharmStatus) + "\"}";
                        } else {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"claiming\": false, \"error\": \"" + escapeJson(lastFreeCharmStatus) + "\"}";
                        }
                    } else if (path.equals("/api/game/trash_set")) {
                        String idStr = params.get("id");
                        String nameStr = params.get("name");
                        String actionStr = params.get("action");
                        try {
                            int tid = Integer.parseInt(idStr != null ? idStr.trim() : "-1");
                            boolean ok = setTrashItem(tid, nameStr, actionStr);
                            if (ok) {
                                jsonResp = "{\"status\": \"ok\", \"id\": " + tid + ", \"action\": \"" + escapeJson("drop".equalsIgnoreCase(actionStr) ? "drop" : "sell") + "\"}";
                            } else {
                                statusCode = 400;
                                jsonResp = "{\"status\": \"error\", \"error\": \"" + escapeJson(lastTrashError) + "\"}";
                            }
                        } catch (NumberFormatException nfe) {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Invalid item id\"}";
                        }
                    } else if (path.equals("/api/game/trash_remove")) {
                        String idStr = params.get("id");
                        try {
                            int tid = Integer.parseInt(idStr != null ? idStr.trim() : "-1");
                            boolean ok = removeTrashItem(tid);
                            jsonResp = "{\"status\": \"ok\", \"removed\": " + ok + ", \"id\": " + tid + "}";
                        } catch (NumberFormatException nfe) {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Invalid item id\"}";
                        }
                    } else if (path.equals("/api/game/box_transfer")) {
                        String dirStr = params.get("direction");
                        String slotStr = params.get("slot");
                        String idStr = params.get("id");
                        try {
                            int slot1 = Integer.parseInt(slotStr != null ? slotStr.trim() : "0");
                            int tid = (idStr != null && !idStr.trim().isEmpty()) ? Integer.parseInt(idStr.trim()) : -1;
                            boolean ok = startBoxTransferWorker(dirStr, slot1, tid);
                            if (ok) {
                                jsonResp = "{\"status\": \"ok\", \"message\": \"" + escapeJson(lastCleanStatus) + "\"}";
                            } else {
                                statusCode = 400;
                                jsonResp = "{\"status\": \"error\", \"error\": \"" + escapeJson(lastBoxTransferError) + "\"}";
                            }
                        } catch (NumberFormatException nfe) {
                            statusCode = 400;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Invalid slot or item id\"}";
                        }
                    } else if (path.equals("/api/game/auto_farm")) {
                        // Batch auto farm sequence with smart map travel & persistent 24/7 state
                        final String mapStr = params.get("map");
                        final String zoneStr = params.get("zone") != null ? params.get("zone") : "";
                        final String rawMode = params.get("mode");
                        final String mode = (rawMode != null && !rawMode.trim().isEmpty()) ? rawMode.trim() : "all";

                        int parsedMap = -1;
                        if (mapStr != null) {
                            String ms = mapStr.trim();
                            if (!ms.isEmpty() && !ms.equalsIgnoreCase("xmap") && !ms.equalsIgnoreCase("keep") && !ms.equals("-1")) {
                                try { parsedMap = Integer.parseInt(ms); } catch (Throwable ignored) {}
                            }
                        }
                        int parsedZone = -1;
                        if (!zoneStr.trim().isEmpty()) {
                            try { parsedZone = Integer.parseInt(zoneStr.trim()); } catch (Throwable ignored) {}
                        }

                        boolean needMapTravel;
                        synchronized (farmLock) {
                            autoFarmActive = true;
                            farmChoiceSaved = true;
                            autoFarmMap = parsedMap;
                            autoFarmZone = parsedZone;
                            autoFarmMode = mode;
                            saveAutoFarmState();

                            if (farmThread != null && farmThread.isAlive()) {
                                farmThread.interrupt();
                            }

                            // Ensure at least one auto-attack skill without wiping user-selected multi-skill list
                            ensureAutoSkillConfigured();
                            syncSelectedSkillToAuto();

                            // Check if we need to travel to another map first
                            Map<String, Object> curStat = getStatus();
                            final Integer initialCurMap = (Integer) curStat.get("map_id");

                            // If user didn't pick a map, lock onto the current hunting map (or first mob map if in a safe town/house)
                            // so reconnecting after maintenance/death always returns to the farming map instead of staying at -1.
                            int targetMapCandidate = parsedMap;
                            if (targetMapCandidate < 0 && initialCurMap != null && initialCurMap.intValue() >= 0) {
                                int curM = initialCurMap.intValue();
                                if (curM == 0 || curM == 21) targetMapCandidate = 1;       // Trái Đất: Làng Aru / Nhà Gôhan -> Đồi hoa cúc
                                else if (curM == 7 || curM == 22) targetMapCandidate = 8;  // Namếc: Làng Mori / Nhà Moori -> Đồi nấm tím
                                else if (curM == 14 || curM == 23) targetMapCandidate = 15;// Xayda: Làng Kakarot / Nhà Broly -> Đồi hoang
                                else targetMapCandidate = curM;
                            }
                            final int effectiveTargetMap = targetMapCandidate;
                            if (effectiveTargetMap >= 0) {
                                autoFarmMap = effectiveTargetMap;
                                saveAutoFarmState();
                            }

                            needMapTravel = (effectiveTargetMap >= 0 && (initialCurMap == null || initialCurMap.intValue() != effectiveTargetMap));

                            setModFlag("alogin", true);
                            setModFlag("sz", true);
                            setModFlag("checklag", true);

                            if (needMapTravel) {
                                // Pause conflicting auto loops and start Xmap immediately on this request
                                if (travelToMap(effectiveTargetMap)) {
                                    lastWatchdogTravelMs = System.currentTimeMillis();
                                } else {
                                    lastWatchdogTravelMs = 0L;
                                }
                            } else {
                                // Already at target map (or keeping current map): apply flags immediately
                                applyFarmModeFlags(mode);
                                setModFlag("locdo", !autoCleanBag);
                                setModFlag("anhat", true);
                                executeModAction("s20");
                            }

                            Thread nextFarm = new Thread(
                                new GameBridgeAgent(TASK_AUTO_FARM, null, null, null, 0, needMapTravel, initialCurMap, effectiveTargetMap, mode),
                                "AutoFarm-Worker"
                            );
                            nextFarm.setDaemon(true);
                            farmThread = nextFarm;
                            nextFarm.start();
                        }

                        jsonResp = "{\"status\": \"ok\", \"message\": \"Auto farm started\", \"map\": \"" + autoFarmMap +
                                   "\", \"traveling\": " + needMapTravel +
                                   ", \"zone\": \"" + escapeJson(zoneStr) +
                                   "\", \"mode\": \"" + escapeJson(mode) + "\"}";
                    } else if (path.equals("/api/game/stop_farm")) {
                        synchronized (farmLock) {
                            autoFarmActive = false;
                            farmChoiceSaved = true;
                            saveAutoFarmState();
                            if (farmThread != null && farmThread.isAlive()) {
                                farmThread.interrupt();
                            }
                            farmThread = null;
                        }
                        stopXmap();
                        setModFlag("ts", false);
                        setModFlag("tdlt", false);
                        setModFlag("gb", false);
                        setModFlag("kvt", false);
                        setModFlag("ak", false);
                        setModFlag("xdh", false);
                        setModFlag("annguoi", false);
                        jsonResp = "{\"status\": \"ok\", \"message\": \"Auto farm stopped & graphics restored\"}";
                    } else if (path.equals("/api/game/login")) {
                        String u = params.get("user");
                        String p = params.get("pass");
                        String svStr = params.get("server");
                        int sv = 0;
                        if (svStr != null && !svStr.trim().isEmpty()) {
                            try { sv = Integer.parseInt(svStr.trim()); } catch (Throwable ignored) {}
                        }
                        boolean ok = directLogin(u, p, sv);
                        if (ok) {
                            jsonResp = "{\"status\": \"ok\", \"method\": \"direct_jvm\", \"server\": " + sv + "}";
                        } else {
                            statusCode = 500;
                            String errMsg = (lastLoginError != null && !lastLoginError.isEmpty()) ? lastLoginError : "Could not invoke direct JVM login";
                            jsonResp = "{\"status\": \"error\", \"error\": \"" + escapeJson(errMsg) + "\"}";
                        }
                    } else if (path.equals("/api/game/frame")) {
                        int q = 62;
                        long sinceSeq = -1L;
                        try {
                            if (params.get("q") != null) q = Integer.parseInt(params.get("q").trim());
                        } catch (Throwable ignored) {}
                        try {
                            if (params.get("since") != null) sinceSeq = Long.parseLong(params.get("since").trim());
                        } catch (Throwable ignored) {}

                        long[] seqOut = new long[1];
                        byte[] imgBytes = captureFrameBytes(q, sinceSeq, seqOut);
                        if (imgBytes == NOT_MODIFIED_SENTINEL) {
                            String hdr304 = "HTTP/1.1 304 Not Modified\r\n" +
                                            "X-Frame-Seq: " + seqOut[0] + "\r\n" +
                                            "Cache-Control: no-store, no-cache\r\n" +
                                            connectionHeaderBlock(keepAlive);
                            out.write(hdr304.getBytes("UTF-8"));
                            out.flush();
                            responseSent = true;
                            if (!keepAlive) break;
                            continue;
                        } else if (imgBytes != null) {
                            String imgHeader = "HTTP/1.1 200 OK\r\n" +
                                               "Content-Type: image/jpeg\r\n" +
                                               "Content-Length: " + imgBytes.length + "\r\n" +
                                               "X-Frame-Seq: " + seqOut[0] + "\r\n" +
                                               "Cache-Control: no-store, no-cache\r\n" +
                                               connectionHeaderBlock(keepAlive);
                            out.write(imgHeader.getBytes("UTF-8"));
                            out.write(imgBytes);
                            out.flush();
                            responseSent = true;
                            if (!keepAlive) break;
                            continue;
                        } else {
                            statusCode = 503;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Canvas not ready\"}";
                        }
                    } else if (path.equals("/api/game/screenshot")) {
                        byte[] imgBytes = captureScreenshotJpeg();
                        if (imgBytes != null) {
                            String imgHeader = "HTTP/1.1 200 OK\r\n" +
                                               "Content-Type: image/jpeg\r\n" +
                                               "Content-Length: " + imgBytes.length + "\r\n" +
                                               "Cache-Control: no-store, no-cache\r\n" +
                                               connectionHeaderBlock(keepAlive);
                            out.write(imgHeader.getBytes("UTF-8"));
                            out.write(imgBytes);
                            out.flush();
                            responseSent = true;
                            if (!keepAlive) break;
                            continue;
                        } else {
                            statusCode = 503;
                            jsonResp = "{\"status\": \"error\", \"error\": \"Canvas not ready\"}";
                        }
                    } else {
                        statusCode = 404;
                        jsonResp = "{\"status\": \"error\", \"error\": \"Not found\"}";
                    }

                    writeJsonResponse(out, statusCode, jsonResp, keepAlive);
                    responseSent = true;
                    if (!keepAlive) break;
                } catch (Throwable t) {
                    if (!responseSent && out != null && !(t instanceof SocketException) && !(t instanceof SocketTimeoutException)) {
                        try {
                            writeJsonResponse(out, 500, "{\"status\": \"error\", \"error\": \"Internal bridge error\"}", false);
                        } catch (Throwable ignored) {}
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { socket.close(); } catch (Throwable ignored) {}
        }
    }

    private static void runAutoFarmWorker(boolean needMapTravel, Integer initialCurMap, int effectiveTargetMap, String mode) {
        try {
            if (!autoFarmActive || Thread.currentThread().isInterrupted()) return;

            // 1. If target map specified and not there yet, monitor Xmap travel until arrival
            if (needMapTravel) {
                System.out.println("[BRIDGE] AutoFarm: Traveling from map " + initialCurMap + " to map " + effectiveTargetMap + "...");
                long startWait = System.currentTimeMillis();
                boolean arrived = false;
                int retryCount = 0;
                Integer lastProgressMap = initialCurMap;

                while (autoFarmActive && !Thread.currentThread().isInterrupted() && (System.currentTimeMillis() - startWait < 60000L)) {
                    Thread.sleep(600);
                    if (!autoFarmActive || Thread.currentThread().isInterrupted()) return;
                    checkAndUnstickXmap();
                    // Keep in-game TDLT (nro.ct.cT) off while traveling across maps
                    try {
                        Class<?> clsCt = getGameClass("nro.ct");
                        if (clsCt != null) {
                            Field fCt = getTypedField(clsCt, "cT", boolean.class);
                            if (fCt != null && fCt.getBoolean(null)) {
                                fCt.setBoolean(null, false);
                            }
                        }
                    } catch (Throwable ignored) {}

                    Map<String, Object> st = getStatus();
                    Integer cm = (Integer) st.get("map_id");
                    Boolean xmapRun = (Boolean) st.get("xmap_running");

                    if (cm != null && cm.intValue() == effectiveTargetMap) {
                        if (Boolean.TRUE.equals(xmapRun)) {
                            stopXmap();
                        }
                        System.out.println("[BRIDGE] AutoFarm: Arrived at target map " + effectiveTargetMap + "!");
                        arrived = true;
                        break;
                    }

                    if (cm != null && (lastProgressMap == null || cm.intValue() != lastProgressMap.intValue())) {
                        lastProgressMap = cm;
                        retryCount = 0;
                    }

                    // If Xmap stopped before reaching effectiveTargetMap, retry up to 2 times without overwriting autoFarmMap
                    if (!Boolean.TRUE.equals(xmapRun)) {
                        if (retryCount < 2) {
                            retryCount++;
                            System.out.println("[BRIDGE] AutoFarm: Xmap paused at map " + cm + ", retrying travel to " + effectiveTargetMap + " (" + retryCount + "/2)...");
                            boolean started = travelToMap(effectiveTargetMap);
                            if (started) {
                                lastWatchdogTravelMs = System.currentTimeMillis();
                            } else {
                                lastWatchdogTravelMs = 0L;
                            }
                            Thread.sleep(started ? 1200 : 2500);
                        } else {
                            // Never overwrite the configured farming map with spawn/town/house map on transient lag/failure;
                            // hand back to the 24/7 watchdog so it keeps retrying Xmap back to effectiveTargetMap.
                            System.out.println("[BRIDGE] AutoFarm: Could not finish travel to map " + effectiveTargetMap + " from map " + cm + " yet; keeping target map " + autoFarmMap + " for watchdog retry.");
                            lastWatchdogTravelMs = 0L;
                            return;
                        }
                    }
                }
                if (!autoFarmActive || Thread.currentThread().isInterrupted()) return;
                if (arrived) {
                    Thread.sleep(600);
                }
            }

            if (!autoFarmActive || Thread.currentThread().isInterrupted()) return;

            // 2. Switch zone only if explicitly specified AND character is not already in that zone
            if (autoFarmZone >= 0) {
                Map<String, Object> stAfter = getStatus();
                Integer cz = (Integer) stAfter.get("zone");
                if (cz == null || cz.intValue() != autoFarmZone) {
                    executeModAction("k" + autoFarmZone);
                    Thread.sleep(600);
                }
            }

            if (!autoFarmActive || Thread.currentThread().isInterrupted()) return;

            // 3. Configure melee skill and apply exact farming mode
            ensureAutoSkillConfigured();
            applyFarmModeFlags(mode);

            if (!autoFarmActive || Thread.currentThread().isInterrupted()) return;

            // 4. Enable Lọc Đồ + Auto Nhặt + Speed
            setModFlag("locdo", true);
            setModFlag("anhat", true);
            executeModAction("s20");

            System.out.println("[BRIDGE] AutoFarm 24/7 mode [" + mode + "] active (map=" + autoFarmMap + ", zone=" + autoFarmZone + ")");
        } catch (InterruptedException ie) {
            System.out.println("[BRIDGE] AutoFarm thread interrupted.");
        } catch (Throwable t) {
            System.out.println("[BRIDGE] AutoFarm error: " + t);
        }
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<String, String>();
        if (q == null || q.isEmpty()) return m;
        for (String pair : q.split("&")) {
            int idx = pair.indexOf("=");
            if (idx > 0) {
                try {
                    String k = URLDecoder.decode(pair.substring(0, idx), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8");
                    m.put(k, v);
                } catch (Throwable ignored) {}
            }
        }
        return m;
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"':  sb.append("\\\""); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        return sb.toString();
    }

    private static void appendJsonValue(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof Boolean) {
            sb.append(v);
        } else if (v instanceof Number) {
            if (v instanceof Double) {
                double d = ((Double) v).doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    sb.append("null");
                    return;
                }
            } else if (v instanceof Float) {
                float f = ((Float) v).floatValue();
                if (Float.isNaN(f) || Float.isInfinite(f)) {
                    sb.append("null");
                    return;
                }
            }
            sb.append(v);
        } else if (v instanceof Map) {
            sb.append("{");
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (!first) sb.append(",");
                first = false;
                String k = (e.getKey() != null) ? e.getKey().toString() : "";
                sb.append("\"").append(escapeJson(k)).append("\":");
                appendJsonValue(sb, e.getValue());
            }
            sb.append("}");
        } else if (v instanceof Collection) {
            sb.append("[");
            boolean first = true;
            for (Object item : (Collection<?>) v) {
                if (!first) sb.append(",");
                first = false;
                appendJsonValue(sb, item);
            }
            sb.append("]");
        } else if (v instanceof Object[]) {
            Object[] arr = (Object[]) v;
            sb.append("[");
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) sb.append(",");
                appendJsonValue(sb, arr[i]);
            }
            sb.append("]");
        } else {
            sb.append("\"").append(escapeJson(v.toString())).append("\"");
        }
    }

    private static String toJson(Map<String, Object> map) {
        StringBuilder sb = new StringBuilder(512);
        appendJsonValue(sb, map);
        return sb.toString();
    }
}
