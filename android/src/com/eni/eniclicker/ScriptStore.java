package com.eni.eniclicker;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 方案的本机持久化，文件为 filesDir/scripts.json。 */
public class ScriptStore {
    private static ScriptStore instance;

    private final File file;
    private final File temp;

    private ScriptStore(Context context) {
        file = new File(context.getFilesDir(), "scripts.json");
        temp = new File(context.getFilesDir(), "scripts.json.tmp");
    }

    public static synchronized ScriptStore get(Context context) {
        if (instance == null) {
            instance = new ScriptStore(context.getApplicationContext());
        }
        return instance;
    }

    public synchronized List<Script> load() {
        ArrayList<Script> list = new ArrayList<>();
        if (!file.exists()) return list;
        try {
            String text = new String(readAll(file), StandardCharsets.UTF_8);
            JSONArray arr = new JSONArray(text);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Script s = Script.fromJson(o);
                if (s.id.isEmpty()) {
                    s.id = String.valueOf(System.currentTimeMillis() + i);
                }
                list.add(s);
            }
        } catch (Exception e) {
            // 文件损坏时不阻塞应用使用，保留一份副本便于排查
            File broken = new File(file.getParentFile(), "scripts.corrupt.json");
            //noinspection ResultOfMethodCallIgnored
            file.renameTo(broken);
            list.clear();
        }
        return list;
    }

    public synchronized void saveAll(List<Script> list) {
        try {
            JSONArray arr = new JSONArray();
            for (Script s : list) {
                arr.put(s.toJson());
            }
            FileOutputStream out = new FileOutputStream(temp);
            out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
            out.close();
            if (!temp.renameTo(file)) {
                // 极少数情况下 rename 失败，退化为直接写
                FileOutputStream direct = new FileOutputStream(file);
                direct.write(arr.toString().getBytes(StandardCharsets.UTF_8));
                direct.close();
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        } catch (Exception ignored) {
        }
    }

    public synchronized Script get(String id) {
        for (Script s : load()) {
            if (s.id.equals(id)) return s;
        }
        return null;
    }

    public synchronized void upsert(Script script) {
        List<Script> list = load();
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(script.id)) {
                list.set(i, script);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            list.add(0, script);
        }
        saveAll(list);
    }

    public synchronized void delete(String id) {
        List<Script> list = load();
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(id)) {
                list.remove(i);
                break;
            }
        }
        saveAll(list);
    }

    private static byte[] readAll(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }
}
