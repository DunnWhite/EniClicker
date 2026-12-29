package com.eni.eniclicker;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;

/** 一个点击方案。 */
public class Script {
    public String id = "";
    public String name = "未命名方案";
    /** 0 表示无限循环。 */
    public int loops = 1;
    /** 每一轮结束后额外等待的毫秒数。 */
    public int loopInterval = 0;
    /** 每次点击的最大随机坐标偏移（像素），0 表示关闭。 */
    public int randomOffset = 0;
    public long updatedAt = 0;
    public final ArrayList<Step> steps = new ArrayList<>();

    public static class Step {
        public int x;
        public int y;
        /** 按下保持时长，毫秒。 */
        public long duration = 50;
        /** 本步点击前的等待时间，毫秒。 */
        public long delay = 300;

        public Step() {
        }

        public Step(int x, int y, long duration, long delay) {
            this.x = x;
            this.y = y;
            this.duration = duration;
            this.delay = delay;
        }
    }

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("name", name);
        o.put("loops", loops);
        o.put("loopInterval", loopInterval);
        o.put("randomOffset", randomOffset);
        o.put("updatedAt", updatedAt);
        JSONArray arr = new JSONArray();
        for (Step s : steps) {
            JSONObject so = new JSONObject();
            so.put("x", s.x);
            so.put("y", s.y);
            so.put("d", s.duration);
            so.put("g", s.delay);
            arr.put(so);
        }
        o.put("steps", arr);
        return o;
    }

    public static Script fromJson(JSONObject o) {
        Script s = new Script();
        s.id = o.optString("id", "");
        s.name = o.optString("name", "未命名方案");
        s.loops = o.optInt("loops", 1);
        s.loopInterval = o.optInt("loopInterval", 0);
        s.randomOffset = o.optInt("randomOffset", 0);
        s.updatedAt = o.optLong("updatedAt", 0);
        JSONArray arr = o.optJSONArray("steps");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject so = arr.optJSONObject(i);
                if (so == null) continue;
                s.steps.add(new Step(
                        so.optInt("x", 0),
                        so.optInt("y", 0),
                        so.optLong("d", 50),
                        so.optLong("g", 300)));
            }
        }
        return s;
    }
}
