package com.local.camoverlay.remote;

import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;

final class Editors {
    private static final String[] BOOLEAN = {"Без изменений", "Включено", "Выключено"};
    private static final String[] CORNERS = {"", "tl", "tr", "bl", "br"};
    private static final String[] LAYOUTS = {"", "regular", "compact", "icon"};
    private static final String[] FONTS = {"", "sans", "serif", "mono"};
    private static final String[] SHAPES = {"", "square", "rounded", "pill"};

    static Form settings(MainActivity ui, LinearLayout area, List<JSONObject> defaults) {
        Form form = new Form(ui, defaults);
        form.fields(area, "Экран", "",
                text("device_name", "Имя телевизора", 64),
                bool("enabled", "Слои оверлея"), bool("notices_enabled", "Временные карточки"),
                bool("fixed_enabled", "Закреплённые индикаторы"), bool("debug", "Отладочный текст"),
                bool("mqtt_banner", "Баннер MQTT"), bool("burn_in_shift", "Сдвиг от выгорания"));
        form.fields(area, "Часы", "clock", bool("enabled", "Показывать"),
                choice("format", "Формат", "", "12h", "24h"), choice("font", "Шрифт", FONTS),
                number("size_sp", "Размер, sp", 12, 72), color("color", "Цвет"),
                choice("corner", "Угол", CORNERS), decimal("opacity", "Прозрачность", 0, 1),
                number("margin_dp", "Отступ, dp", 0, 96));
        form.fields(area, "Фон", "background", bool("enabled", "Показывать"),
                color("color", "Цвет"), decimal("opacity", "Прозрачность", 0, 1));
        form.fields(area, "Макет карточки", "notice", styles(false));
        form.fields(area, "Изображения", "media", new Field("image_origins", "Разрешённые HTTPS-источники, по одному в строке",
                Kind.ORIGINS, null, 0, 0, 2048));
        return form;
    }

    static Form card(MainActivity ui, LinearLayout area, List<JSONObject> defaults, boolean fixed) {
        Form form = new Form(ui, defaults);
        List<Field> entries = new ArrayList<>(Arrays.asList(text("title", "Заголовок", 160),
                text("text", "Текст", 500), text("source", "Источник", 80),
                text("icon", "Иконка MDI", 80), text("small_icon", "Малая иконка MDI", 80),
                color("icon_color", "Цвет иконки")));
        if (fixed) {
            entries.add(bool("visible", "Показывать"));
            entries.add(number("expires_at_ms", "Абсолютный срок, Unix ms", 1, 9.0e15));
        } else {
            entries.add(text("image_url", "Изображение по разрешённому HTTPS URL", 2048));
        }
        entries.addAll(Arrays.asList(styles(fixed)));
        form.fields(area, fixed ? "Поля индикатора" : "Поля карточки", "", entries.toArray(new Field[0]));
        return form;
    }

    private static Field[] styles(boolean fixed) {
        return new Field[]{
                number("duration_ms", "Длительность, мс", fixed ? 1 : 500, fixed ? 2_592_000_000L : 120_000L),
                choice("layout", "Макет", LAYOUTS), choice("corner", "Угол", CORNERS),
                number("margin_dp", "Отступ, dp", 0, 96), number("padding_dp", "Поля, dp", 0, 40),
                number("width_dp", "Ширина, dp", 96, 720), number("title_sp", "Заголовок, sp", 12, 56),
                number("text_sp", "Текст, sp", 10, 48), choice("font", "Шрифт", FONTS),
                color("text_color", "Цвет текста"), color("background_color", "Цвет карточки"),
                color("border_color", "Цвет рамки"), number("border_dp", "Ширина рамки, dp", 0, 8),
                choice("shape", "Форма", SHAPES), decimal("opacity", "Прозрачность", 0, 1),
                bool("show_title", "Заголовок"), bool("show_text", "Текст"), bool("show_source", "Источник"),
                bool("show_image", "Изображение")};
    }

    static JSONObject merge(JSONObject base, JSONObject patch) {
        try {
            JSONObject result = new JSONObject(base.toString());
            Iterator<String> keys = patch.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object value = patch.get(key);
                if (value == JSONObject.NULL) result.remove(key);
                else if (value instanceof JSONObject) {
                    JSONObject original = result.optJSONObject(key);
                    result.put(key, merge(original == null ? new JSONObject() : original, (JSONObject) value));
                } else {
                    result.put(key, value);
                }
            }
            return result;
        } catch (JSONException e) {
            throw new IllegalArgumentException("Проверьте значения редактора");
        }
    }

    static final class Form {
        private final MainActivity ui;
        private final List<JSONObject> defaults;
        private final List<Control> controls = new ArrayList<>();

        Form(MainActivity ui, List<JSONObject> defaults) {
            this.ui = ui;
            this.defaults = defaults;
        }

        void fields(LinearLayout area, String heading, String scope, Field... fields) {
            LinearLayout body = ui.disclosure(area, heading);
            for (Field field : fields) {
                Object original = value(scope, field.key);
                View view;
                String initialText = original instanceof JSONArray ? lines((JSONArray) original)
                        : original == null ? "" : original.toString();
                switch (field.kind) {
                    case BOOLEAN:
                        view = ui.spinner(body, field.label, BOOLEAN,
                                original instanceof Boolean ? (Boolean) original ? 1 : 2 : 0);
                        break;
                    case CHOICE:
                        int selected = Arrays.asList(field.choices).indexOf(initialText);
                        String[] labels = field.choices.clone();
                        labels[0] = "Без изменений";
                        view = ui.spinner(body, field.label, labels, Math.max(0, selected));
                        break;
                    default:
                        int type = InputType.TYPE_CLASS_TEXT;
                        if (field.kind == Kind.DECIMAL) type = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL;
                        if (field.kind == Kind.NUMBER) type = InputType.TYPE_CLASS_NUMBER;
                        if (field.kind == Kind.ORIGINS) type |= InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_VARIATION_URI;
                        EditText input = ui.edit(body, field.label, initialText, type);
                        if (defaults.size() > 1 && original == null) input.setHint("Разные значения");
                        if (field.kind == Kind.COLOR) input.setHint("#RRGGBB или #AARRGGBB");
                        if (field.key.equals("icon") || field.key.equals("small_icon")) input.setHint("mdi:bell");
                        view = input;
                        break;
                }
                controls.add(new Control(scope, field, view, original, initialText));
            }
        }

        JSONObject data(boolean changedOnly) {
            JSONObject result = new JSONObject();
            try {
                for (Control control : controls) {
                    Object value = control.read(changedOnly);
                    if (value == null) continue;
                    JSONObject destination = result;
                    if (!control.scope.isEmpty()) {
                        destination = result.optJSONObject(control.scope);
                        if (destination == null) {
                            destination = new JSONObject();
                            result.put(control.scope, destination);
                        }
                    }
                    destination.put(control.field.key, value);
                }
            } catch (JSONException e) {
                throw new IllegalArgumentException("Проверьте значения редактора");
            }
            return result;
        }

        private Object value(String scope, String key) {
            Object value = null;
            boolean first = true;
            for (JSONObject entry : defaults) {
                JSONObject group = scope.isEmpty() ? entry : entry.optJSONObject(scope);
                Object other = group == null ? null : group.opt(key);
                if (!first && !Objects.equals(String.valueOf(value), String.valueOf(other))) return null;
                first = false;
                value = other;
            }
            return value == JSONObject.NULL ? null : value;
        }
    }

    private static final class Control {
        final String scope;
        final Field field;
        final View view;
        final Object initial;
        final String initialText;

        Control(String scope, Field field, View view, Object initial, String initialText) {
            this.scope = scope;
            this.field = field;
            this.view = view;
            this.initial = initial;
            this.initialText = initialText;
        }

        Object read(boolean changedOnly) {
            if (view instanceof Spinner) {
                int choice = ((Spinner) view).getSelectedItemPosition();
                if (choice <= 0) return null;
                Object value = field.kind == Kind.BOOLEAN ? choice == 1 : field.choices[choice];
                return changedOnly && Objects.equals(value, initial) ? null : value;
            }
            String text = ((EditText) view).getText().toString().trim();
            if (changedOnly && text.equals(initialText)) return null;
            if (field.kind == Kind.ORIGINS) {
                JSONArray values = new JSONArray();
                for (String line : text.split("\\s+")) {
                    if (line.isEmpty()) continue;
                    if (!line.startsWith("https://") || line.length() > 300 || values.length() >= 16) invalid();
                    values.put(line);
                }
                return values;
            }
            if (text.isEmpty()) {
                return initial != null && changedOnly ? JSONObject.NULL : null;
            }
            if (field.kind == Kind.NUMBER || field.kind == Kind.DECIMAL) {
                try {
                    Number number;
                    if (field.kind == Kind.NUMBER) number = Long.parseLong(text);
                    else number = Double.parseDouble(text);
                    if (!Double.isFinite(number.doubleValue()) || number.doubleValue() < field.min ||
                            number.doubleValue() > field.max) invalid();
                    return number;
                } catch (NumberFormatException e) {
                    invalid();
                }
            }
            if (field.kind == Kind.COLOR && !text.matches("#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})")) invalid();
            if (text.length() > field.limit) invalid();
            return text;
        }

        private void invalid() {
            throw new IllegalArgumentException("Проверьте поле «" + field.label + "»");
        }
    }

    private static String lines(JSONArray items) {
        List<String> values = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) values.add(items.optString(i));
        return String.join("\n", values);
    }

    private static Field choice(String key, String title, String... options) {
        return new Field(key, title, Kind.CHOICE, options, 0, 0, 0);
    }

    private static Field decimal(String key, String title, double min, double max) {
        return new Field(key, title, Kind.DECIMAL, null, min, max, 0);
    }

    private static Field number(String key, String title, double min, double max) {
        return new Field(key, title, Kind.NUMBER, null, min, max, 0);
    }

    private static Field color(String key, String title) {
        return new Field(key, title, Kind.COLOR, null, 0, 0, 9);
    }

    private static Field text(String key, String title, int limit) {
        return new Field(key, title, Kind.TEXT, null, 0, 0, limit);
    }

    private static Field bool(String key, String title) {
        return new Field(key, title, Kind.BOOLEAN, null, 0, 0, 0);
    }

    private enum Kind { CHOICE, BOOLEAN, TEXT, NUMBER, DECIMAL, COLOR, ORIGINS }

    private static final class Field {
        final String key;
        final String label;
        final Kind kind;
        final String[] choices;
        final double min;
        final double max;
        final int limit;

        Field(String key, String label, Kind kind, String[] choices, double min, double max, int limit) {
            this.key = key;
            this.label = label;
            this.kind = kind;
            this.choices = choices;
            this.min = min;
            this.max = max;
            this.limit = limit;
        }
    }
}
