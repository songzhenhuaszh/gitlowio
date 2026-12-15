package com.lowiogit;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.RoamingType;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.lowiogit.GitCliRunner.ChangedFile;

import java.nio.file.Path;
import java.util.*;

/** Local metadata only. No Git writes, VCS refresh or enumeration of the worktree. */
@State(name = "LowIoGitChangeLists", storages = @Storage(value = "lowio-change-lists.xml", roamingType = RoamingType.DISABLED))
public final class ChangeLists implements PersistentStateComponent<ChangeLists.Data> {
    static final String DEFAULT = "default", ALL = "*";
    static final String DEFAULT_NAME = "默认列表", ALL_NAME = "全部列表";

    public static final class Data {
        public List<StoredList> lists = new ArrayList<>();
    }

    public static final class StoredList {
        public String root = "", branch = "", id = "", name = "";
        public boolean active;
        public List<String> paths = new ArrayList<>();
    }

    record Scope(Path root, String branch) {
        Scope { root = root.toAbsolutePath().normalize(); }
    }

    private final Map<Scope, Board> boards = new LinkedHashMap<>();

    static ChangeLists instance() {
        return ApplicationManager.getApplication().getService(ChangeLists.class);
    }

    synchronized Board board(Path root, String branch) {
        return boards.computeIfAbsent(new Scope(root, branch), Board::new);
    }

    @Override public synchronized Data getState() {
        long start = System.nanoTime();
        Data data = new Data();
        for (Board board : boards.values()) board.store(data);
        GitActivity.memory("LIST", "list-snapshot", System.nanoTime() - start, "lists=" + data.lists.size());
        return data;
    }

    @Override public synchronized void loadState(Data data) {
        long start = System.nanoTime();
        boards.clear();
        for (StoredList item : data.lists) {
            if (item.root.isBlank() || item.branch.isBlank() || item.id.isBlank()
                    || DEFAULT.equals(item.id) || ALL.equals(item.id)) continue;
            try {
                Board board = board(Path.of(item.root), item.branch);
                if (board.names.containsKey(item.id)) continue;
                board.names.put(item.id, board.validate(item.name, null));
                for (String path : item.paths) board.members.putIfAbsent(path, item.id);
                if (item.active) board.active = item.id;
            } catch (IllegalArgumentException ignored) {
                // Ignore a malformed entry without disturbing other repositories.
            }
        }
        GitActivity.memory("LIST", "list-restore", System.nanoTime() - start, "lists=" + data.lists.size());
    }

    /** UI mutations happen on the EDT. Persistence snapshots may be requested on a pooled thread. */
    static final class Board {
        final Scope scope;
        private final Map<String, String> names = new LinkedHashMap<>();
        private final Map<String, String> members = new HashMap<>();
        private final List<Runnable> listeners = new ArrayList<>();
        private String active = DEFAULT;

        Board(Scope scope) {
            this.scope = scope;
            names.put(DEFAULT, DEFAULT_NAME);
        }

        void listen(Runnable listener) { listeners.add(listener); }
        void detach(Runnable listener) { listeners.remove(listener); }
        private void changed() { List.copyOf(listeners).forEach(Runnable::run); }

        synchronized String active() { return active; }
        synchronized String owner(String path) { return members.getOrDefault(path, DEFAULT); }
        synchronized Map<String, String> names() { return new LinkedHashMap<>(names); }
        synchronized void activate(String id) {
            if (names.containsKey(id)) active = id;
        }

        private String validate(String input, String except) {
            String name = input.strip();
            if (name.isEmpty() || name.length() > 60 || name.chars().anyMatch(Character::isISOControl)
                    || name.startsWith("<")) throw new IllegalArgumentException("请输入 1 到 60 个字符的纯文本名称。");
            if (ALL_NAME.equalsIgnoreCase(name) || names.entrySet().stream()
                    .anyMatch(e -> !e.getKey().equals(except) && name.equalsIgnoreCase(e.getValue())))
                throw new IllegalArgumentException("列表名称已存在，请换一个名称。");
            return name;
        }

        synchronized String create(String name, List<ChangedFile> files) {
            long start = System.nanoTime();
            String id = UUID.randomUUID().toString();
            names.put(id, validate(name, null));
            active = id;
            assign(files, id);
            GitActivity.memory("LIST", "list-create", System.nanoTime() - start, "files=" + files.size());
            return id;
        }

        synchronized void rename(String id, String name) {
            long start = System.nanoTime();
            requireCustom(id);
            names.put(id, validate(name, id));
            changed();
            GitActivity.memory("LIST", "list-rename", System.nanoTime() - start, "");
        }

        private void requireCustom(String id) {
            if (DEFAULT.equals(id) || !names.containsKey(id)) throw new IllegalArgumentException("请先选择自定义列表。");
        }

        synchronized void remove(String id) {
            long start = System.nanoTime();
            requireCustom(id);
            members.values().removeIf(id::equals);
            names.remove(id);
            if (active.equals(id)) active = DEFAULT;
            changed();
            GitActivity.memory("LIST", "list-delete", System.nanoTime() - start, "");
        }

        synchronized void move(List<ChangedFile> files, String id) {
            long start = System.nanoTime();
            assign(files, id);
            GitActivity.memory("LIST", "list-move", System.nanoTime() - start, "files=" + files.size());
        }

        private void assign(List<ChangedFile> files, String id) {
            if (!names.containsKey(id)) throw new IllegalArgumentException("目标列表已不存在，请重新选择。");
            for (var f : files) {
                if (DEFAULT.equals(id)) members.remove(f.path);
                else members.put(f.path, id);
            }
            changed();
        }

        // Use only a real status result. A filtered view or a scan with -uno cannot prove missing paths are clean.
        synchronized void reconcile(List<ChangedFile> files, boolean includeUntracked) {
            if (members.isEmpty()) return;
            long start = System.nanoTime();
            boolean modified = false;
            Set<String> present = new HashSet<>();
            for (var f : files) present.add(f.path);
            for (var f : files) {
                if (f.oldPath == null || present.contains(f.oldPath)) continue;
                String former = members.remove(f.oldPath);
                if (former != null) {
                    members.putIfAbsent(f.path, former);
                    modified = true;
                }
            }
            if (includeUntracked && members.keySet().retainAll(present)) modified = true;
            if (modified) changed();
            GitActivity.memory("LIST", "list-reconcile", System.nanoTime() - start, "files=" + files.size());
        }

        synchronized void submitted(List<ChangedFile> files, boolean indexOnly) {
            long start = System.nanoTime();
            boolean modified = false;
            for (var f : files) {
                if (indexOnly && f.isPartial()) continue;
                if (members.remove(f.path) != null) modified = true;
            }
            if (modified) changed();
            GitActivity.memory("LIST", "list-submitted", System.nanoTime() - start, "files=" + files.size());
        }

        private synchronized void store(Data data) {
            Map<String, StoredList> byId = new LinkedHashMap<>();
            names.forEach((id, name) -> {
                if (DEFAULT.equals(id)) return;
                StoredList item = new StoredList();
                item.root = scope.root().toString();
                item.branch = scope.branch();
                item.id = id;
                item.name = name;
                item.active = id.equals(active);
                byId.put(id, item);
            });
            members.forEach((path, id) -> byId.get(id).paths.add(path));
            byId.values().forEach(item -> item.paths.sort(String::compareTo));
            data.lists.addAll(byId.values());
        }
    }
}
