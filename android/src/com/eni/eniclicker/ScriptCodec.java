package com.eni.eniclicker;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * 脚本码编解码，完全离线。
 * 格式：ENI1- + Base64URL( CRC32(4字节, 大端) + raw-deflate(JSON) )，无填充。
 */
public class ScriptCodec {
    private static final String PREFIX = "ENI1-";
    private static final int FLAGS = Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING;
    private static final int MAX_CODE_BYTES = 512 * 1024;

    public static String encode(Script script) {
        try {
            JSONObject o = new JSONObject();
            o.put("v", 1);
            o.put("n", script.name);
            o.put("l", script.loops);
            o.put("i", script.loopInterval);
            o.put("r", script.randomOffset);
            JSONArray arr = new JSONArray();
            for (Script.Step s : script.steps) {
                JSONArray step = new JSONArray();
                step.put(s.x);
                step.put(s.y);
                step.put(s.duration);
                step.put(s.delay);
                arr.put(step);
            }
            o.put("s", arr);

            byte[] raw = o.toString().getBytes(StandardCharsets.UTF_8);
            CRC32 crc = new CRC32();
            crc.update(raw);
            long value = crc.getValue();

            Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION, true);
            deflater.setInput(raw);
            deflater.finish();
            ByteArrayOutputStream deflated = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                deflated.write(buf, 0, n);
            }
            deflater.end();

            byte[] compressed = deflated.toByteArray();
            byte[] payload = new byte[4 + compressed.length];
            payload[0] = (byte) (value >>> 24);
            payload[1] = (byte) (value >>> 16);
            payload[2] = (byte) (value >>> 8);
            payload[3] = (byte) value;
            System.arraycopy(compressed, 0, payload, 4, compressed.length);
            return PREFIX + Base64.encodeToString(payload, FLAGS);
        } catch (Exception e) {
            return "";
        }
    }

    public static Script decode(String input) throws Exception {
        if (input == null) throw new Exception("脚本码为空");
        String text = input.trim().replaceAll("\\s+", "");
        if (!text.startsWith(PREFIX)) throw new Exception("缺少 ENI1- 前缀");
        String body = text.substring(PREFIX.length());
        if (body.isEmpty()) throw new Exception("脚本码为空");

        byte[] payload;
        try {
            payload = Base64.decode(body, FLAGS);
        } catch (IllegalArgumentException e) {
            throw new Exception("脚本码包含无效字符");
        }
        if (payload.length < 5) throw new Exception("脚本码不完整");

        long expected = ((long) (payload[0] & 0xFF) << 24)
                | ((payload[1] & 0xFF) << 16)
                | ((payload[2] & 0xFF) << 8)
                | (payload[3] & 0xFF);

        byte[] raw;
        Inflater inflater = new Inflater(true);
        try {
            inflater.setInput(payload, 4, payload.length - 4);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!inflater.finished()) {
                int n;
                try {
                    n = inflater.inflate(buf);
                } catch (Exception e) {
                    break;
                }
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break;
                } else {
                    out.write(buf, 0, n);
                    if (out.size() > MAX_CODE_BYTES) throw new Exception("脚本数据过大");
                }
            }
            raw = out.toByteArray();
        } finally {
            inflater.end();
        }
        if (raw.length == 0) throw new Exception("脚本数据无法解压");

        CRC32 crc = new CRC32();
        crc.update(raw);
        if (crc.getValue() != expected) throw new Exception("校验失败，脚本码可能不完整");

        JSONObject o = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        if (o.optInt("v", 0) != 1) throw new Exception("不支持的脚本版本");

        Script script = new Script();
        script.id = String.valueOf(System.currentTimeMillis());
        String name = o.optString("n", "导入方案").trim();
        if (name.isEmpty()) name = "导入方案";
        if (name.length() > 60) throw new Exception("方案名称过长");
        script.name = name;
        int loops = o.optInt("l", 1);
        script.loops = Math.max(0, Math.min(1000000, loops));
        script.loopInterval = Math.max(0, Math.min(3600000, o.optInt("i", 0)));
        script.randomOffset = Math.max(0, Math.min(500, o.optInt("r", 0)));
        script.updatedAt = System.currentTimeMillis();

        JSONArray arr = o.optJSONArray("s");
        if (arr == null || arr.length() == 0) throw new Exception("方案中没有点击步骤");
        if (arr.length() > 500) throw new Exception("步骤数量过多");
        for (int i = 0; i < arr.length(); i++) {
            JSONArray step = arr.optJSONArray(i);
            if (step == null || step.length() < 4) throw new Exception("步骤数据损坏");
            int x = step.optInt(0, -1);
            int y = step.optInt(1, -1);
            long duration = step.optLong(2, -1);
            long delay = step.optLong(3, -1);
            if (x < 0 || x > 20000 || y < 0 || y > 20000) throw new Exception("坐标超出范围");
            if (duration < 1 || duration > 60000) throw new Exception("点击时长超出范围");
            if (delay < 0 || delay > 3600000) throw new Exception("间隔时长超出范围");
            script.steps.add(new Script.Step(x, y, duration, delay));
        }
        return script;
    }
}
