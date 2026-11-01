package cn.aqcraft.iusse.platform;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** 以 "a.b.c" 路径读取的只读配置视图；缺失键回退到 defaults。 */
public final class ConfigView {

    private final Map<String, Object> root;
    private final ConfigView defaults;

    public ConfigView(Map<String, Object> root, ConfigView defaults) {
        this.root = root == null ? Collections.<String, Object>emptyMap() : root;
        this.defaults = defaults;
    }

    public Object get(String path) {
        Object value = find(root, path);
        if (value == null && defaults != null) {
            return defaults.get(path);
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private static Object find(Map<String, Object> map, String path) {
        Object current = map;
        for (String part : path.split("\\.")) {
            if (!(current instanceof Map)) {
                return null;
            }
            current = ((Map<String, Object>) current).get(part);
        }
        return current;
    }

    public String getString(String path) {
        Object value = get(path);
        return value == null || value instanceof Map || value instanceof List ? null : String.valueOf(value);
    }

    public String getString(String path, String def) {
        String value = getString(path);
        return value == null ? def : value;
    }

    public boolean getBoolean(String path, boolean def) {
        Object value = get(path);
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof String) {
            String s = ((String) value).trim();
            if (s.equalsIgnoreCase("true")) {
                return true;
            }
            if (s.equalsIgnoreCase("false")) {
                return false;
            }
        }
        return def;
    }

    public int getInt(String path, int def) {
        Object value = get(path);
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof String) {
            try {
                return Integer.parseInt(((String) value).trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    public long getLong(String path, long def) {
        Object value = get(path);
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value instanceof String) {
            try {
                return Long.parseLong(((String) value).trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    public double getDouble(String path, double def) {
        Object value = get(path);
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        if (value instanceof String) {
            try {
                return Double.parseDouble(((String) value).trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    public List<String> getStringList(String path) {
        Object value = get(path);
        List<String> result = new ArrayList<String>();
        if (value instanceof List) {
            for (Object element : (List<?>) value) {
                if (element != null && !(element instanceof Map) && !(element instanceof List)) {
                    result.add(String.valueOf(element));
                }
            }
        }
        return result;
    }

    public List<Long> getLongList(String path) {
        Object value = get(path);
        List<Long> result = new ArrayList<Long>();
        if (value instanceof List) {
            for (Object element : (List<?>) value) {
                if (element instanceof Number) {
                    result.add(((Number) element).longValue());
                } else if (element instanceof String) {
                    try {
                        result.add(Long.parseLong(((String) element).trim()));
                    } catch (NumberFormatException ignored) {
                        // 跳过非数字
                    }
                }
            }
        }
        return result;
    }

    public List<Map<?, ?>> getMapList(String path) {
        Object value = get(path);
        List<Map<?, ?>> result = new ArrayList<Map<?, ?>>();
        if (value instanceof List) {
            for (Object element : (List<?>) value) {
                if (element instanceof Map) {
                    result.add((Map<?, ?>) element);
                }
            }
        }
        return result;
    }
}
