package eu.faircode.email;

/*
    This file is part of FairEmail.

    FairEmail is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    FairEmail is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with FairEmail.  If not, see <http://www.gnu.org/licenses/>.

    Copyright 2018-2026 by Marcel Bokhorst (M66B)
*/

import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.DragEvent;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.content.res.AppCompatResources;
import androidx.core.graphics.ColorUtils;
import androidx.preference.PreferenceManager;
import androidx.recyclerview.widget.RecyclerView;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

// shiroikuma fork: the filter head, one look for every list that is narrowed
// (the black-yellow theme, section "Filters"). From the top: the search field
// with the count, the share bar where the entries fall into exclusive states,
// the filter row (what is on as tokens, else the pinned filters; the fold
// button with the number of things that are on) and the fold-under in its two
// sizes. A screen describes its filters as groups of chips and is told about
// every tap; the head keeps the order, the pins and the fold state per screen.
// It is shown under the Custom theme only: every other theme keeps the menus
// of upstream. Here the head is folded away until it is asked for: the search
// field and the filters each have an icon in the top bar (menu), the one of
// the filters with the number of things that are on.
final class SkFilters {
    static final String PREFIX = "sk_filters_";

    static final class Chip {
        final String key;
        final CharSequence label;
        final int icon;
        final int colorRes;
        boolean on;
        boolean base;    // on, but the default: not counted, no token
        boolean fixed;   // stays first in its group, is not dragged
        int count = -1;  // shown from zero up
        CharSequence help;

        Chip(String key, CharSequence label, int icon, int colorRes) {
            this.key = key;
            this.label = label;
            this.icon = icon;
            this.colorRes = colorRes;
        }

        Chip on(boolean on) {
            this.on = on;
            return this;
        }

        Chip base(boolean base) {
            this.base = base;
            return this;
        }

        Chip fixed() {
            this.fixed = true;
            return this;
        }

        Chip count(int count) {
            this.count = count;
            return this;
        }

        Chip help(CharSequence help) {
            this.help = help;
            return this;
        }
    }

    static final class Group {
        final String key;
        final CharSequence label;
        final int icon;
        final int colorRes;
        final int helpRes; // a format that takes the label of a chip
        int tokenRes;      // a format for the label of a token, where the bare label would mislead
        boolean state;     // exclusive states: first group, drawn as the share bar
        boolean sort;      // the order of the list: last group
        List<Chip> chips = new ArrayList<>();

        Group(String key, CharSequence label, int icon, int colorRes, int helpRes) {
            this.key = key;
            this.label = label;
            this.icon = icon;
            this.colorRes = colorRes;
            this.helpRes = helpRes;
        }

        Group add(Chip chip) {
            chips.add(chip);
            return this;
        }
    }

    interface Host {
        // The filters as they are now
        List<Group> groups();

        // A tap on a chip, a token or a segment of the share bar
        void onChip(Group group, Chip chip);

        // Everything back to its default
        void onClear();

        // The text of the search field; submit is the search key
        void onQuery(String text, boolean submit);

        // The options of the search field, when the head was made with them
        void onMore(View anchor);
    }

    private static final class Tag {
        Group group;
        Chip chip;
    }

    private static final class Drag {
        View view;
        Group group;
        Chip chip;       // null: a group line is carried
        boolean fromRow;
        boolean overRow;
        boolean overPanel;
        boolean moved;
        float startX = Float.NaN;
        float startY;
        View lastTarget;
    }

    private final Context context;
    private final String screen;
    private final Host host;
    private final boolean live;
    private final boolean more;
    private final String[] defaultPins;
    private final SharedPreferences prefs;
    private final NumberFormat NF = NumberFormat.getNumberInstance();

    private LinearLayout root;
    private LinearLayout field;
    private LinearLayout section;
    private boolean searchable;
    private boolean showSearch;
    private boolean showFilters;
    private EditText etQuery;
    private TextView tvTextClear;
    private TextView tvClear;
    private TextView tvCount;
    private Bar bar;
    private LinearLayout row;
    private HorizontalScrollView rowScroll;
    private LinearLayout rowChips;
    private ImageView foldIcon;
    private TextView badge;
    private LinearLayout panel;

    private List<Group> groups = new ArrayList<>();
    private final Map<String, ViewGroup> lineChips = new HashMap<>();
    private Integer found;
    private Integer total;
    private boolean scrolledAway;
    private boolean quiet;
    private Drag drag;

    static boolean enabled(Context context) {
        return (context != null && CustomThemeColors.isCustomTheme(context));
    }

    static boolean isFilterKey(String key) {
        return (key != null && key.startsWith(PREFIX));
    }

    // Order and pins of every screen back to the default
    static void resetOrder(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        SharedPreferences.Editor editor = prefs.edit();
        for (String key : prefs.getAll().keySet())
            if (key.startsWith(PREFIX) &&
                    (key.endsWith("_pins") || key.endsWith("_groups") || key.contains("_order_")))
                editor.remove(key);
        editor.apply();
    }

    // The measures, settable on the UI page
    static final String M_FRAME = PREFIX + "m_frame";
    static final String M_GLOW = PREFIX + "m_glow";
    static final String M_BAR = PREFIX + "m_bar";
    static final String M_DIM = PREFIX + "m_dim";
    static final int D_FRAME = 3;
    static final int D_GLOW = 4;
    static final int D_BAR = 4;
    static final int D_DIM = 38;

    SkFilters(Context context, String screen, int hintRes, boolean live, boolean more,
              String[] defaultPins, Host host) {
        this.context = context;
        this.screen = screen;
        this.host = host;
        this.live = live;
        this.more = more;
        this.defaultPins = (defaultPins == null ? new String[0] : defaultPins);
        this.prefs = PreferenceManager.getDefaultSharedPreferences(context);
        build(hintRes);
        refresh();
    }

    // The head above the screen it belongs to
    static View wrap(SkFilters head, View content) {
        LinearLayout box = new LinearLayout(content.getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        box.addView(head.root, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return box;
    }

    View view() {
        return root;
    }

    private int c(int res) {
        return SkPage.color(context, res);
    }

    private int dp(float value) {
        return SkWidgets.dp(context, value);
    }

    private int m(String key, int dflt) {
        return prefs.getInt(key, dflt);
    }

    private String key(String name) {
        return PREFIX + screen + "_" + name;
    }

    // --- the views ---

    private void build(int hintRes) {
        root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(8), dp(6), dp(8), dp(4));
        root.setBackgroundColor(c(R.color.customColorBackground));
        root.setFocusable(true);
        root.setFocusableInTouchMode(true);
        root.setOnDragListener(new View.OnDragListener() {
            @Override
            public boolean onDrag(View v, DragEvent event) {
                try {
                    return SkFilters.this.onDrag(event);
                } catch (Throwable ex) {
                    Log.e(ex);
                    return false;
                }
            }
        });

        // The search field
        searchable = (hintRes != 0);
        field = new LinearLayout(context);
        field.setOrientation(LinearLayout.HORIZONTAL);
        field.setGravity(Gravity.CENTER_VERTICAL);
        field.setMinimumHeight(dp(44));
        field.setPadding(dp(14), 0, dp(6), 0);
        field.setBackground(new Frame(c(R.color.customColorFilterFieldFrame), dp(1.25f), -1, 0, 0));

        ImageView search = new ImageView(context);
        search.setImageResource(R.drawable.twotone_search_24);
        search.setColorFilter(c(R.color.customColorFilterFieldFrame));
        field.addView(search, new LinearLayout.LayoutParams(dp(22), dp(22)));
        search.setVisibility(hintRes == 0 ? View.INVISIBLE : View.VISIBLE);

        etQuery = new EditText(context);
        etQuery.setBackground(null);
        etQuery.setSingleLine(true);
        etQuery.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        etQuery.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        etQuery.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        etQuery.setTextColor(c(R.color.customColorFilterFieldText));
        etQuery.setHintTextColor(c(R.color.customColorFilterCountTotal));
        if (hintRes == 0) {
            // A list that is not searched: the field keeps the count and the clearing
            etQuery.setEnabled(false);
            etQuery.setFocusable(false);
        } else
            etQuery.setHint(hintRes);
        etQuery.setPadding(dp(10), dp(4), dp(6), dp(4));
        field.addView(etQuery, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        etQuery.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                tvTextClear.setVisibility(s.length() > 0 ? View.VISIBLE : View.GONE);
                if (quiet)
                    return;
                if (live)
                    host.onQuery(s.toString(), false);
                marks();
            }
        });
        etQuery.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                        (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER &&
                                event.getAction() == KeyEvent.ACTION_DOWN)) {
                    Helper.hideKeyboard(etQuery);
                    host.onQuery(etQuery.getText().toString(), true);
                    return true;
                }
                return false;
            }
        });

        tvTextClear = mark("✕", 15, R.color.customColorFilterCountTotal, R.string.sk_filters_clear_text);
        tvTextClear.setVisibility(View.GONE);
        tvTextClear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                etQuery.setText("");
            }
        });
        field.addView(tvTextClear);

        tvClear = mark("✕", 18, R.color.customColorFilterCount, R.string.sk_filters_clear_all);
        tvClear.setTypeface(Typeface.DEFAULT_BOLD);
        tvClear.setVisibility(View.GONE);
        tvClear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                clear();
            }
        });
        field.addView(tvClear);

        tvCount = new TextView(context);
        tvCount.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tvCount.setSingleLine(true);
        tvCount.setPadding(dp(2), 0, dp(8), 0);
        field.addView(tvCount);

        if (more) {
            TextView tvMore = mark("⋮", 18, R.color.customColorFilterFieldFrame, R.string.sk_filters_more);
            tvMore.setTypeface(Typeface.DEFAULT_BOLD);
            tvMore.setGravity(Gravity.CENTER);
            tvMore.setPadding(0, 0, 0, 0);
            tvMore.setBackground(new Frame(c(R.color.customColorFilterFieldFrame), dp(1.25f), -1, 0, 0));
            tvMore.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    host.onMore(v);
                }
            });
            field.addView(tvMore, new LinearLayout.LayoutParams(dp(32), dp(32)));
        }
        root.addView(field, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // The filters: what the icon in the top bar shows and folds away
        section = new LinearLayout(context);
        section.setOrientation(LinearLayout.VERTICAL);
        root.addView(section, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // The share bar
        bar = new Bar(context);
        bar.setVisibility(View.GONE);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(20));
        blp.setMargins(dp(10), 0, dp(10), 0);
        section.addView(bar, blp);

        // The filter row
        row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        rowScroll = new HorizontalScrollView(context);
        rowScroll.setHorizontalScrollBarEnabled(false);
        rowChips = new LinearLayout(context);
        rowChips.setOrientation(LinearLayout.HORIZONTAL);
        rowChips.setGravity(Gravity.CENTER_VERTICAL);
        rowScroll.addView(rowChips, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(rowScroll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        FrameLayout fold = new FrameLayout(context);
        foldIcon = new ImageView(context);
        foldIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        foldIcon.setColorFilter(c(R.color.customColorFilterChipFrame));
        foldIcon.setContentDescription(context.getString(R.string.sk_filters_fold));
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(dp(40), dp(40));
        ilp.gravity = Gravity.CENTER;
        fold.addView(foldIcon, ilp);
        badge = new TextView(context);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setGravity(Gravity.CENTER);
        badge.setTextColor(c(R.color.customColorFilterBadgeText));
        badge.setMinWidth(dp(17));
        badge.setMinHeight(dp(17));
        badge.setPadding(dp(4), 0, dp(4), 0);
        badge.setBackground(new Frame(c(R.color.customColorFilterBadge), 0, -1, 0, 0));
        FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(17));
        glp.gravity = Gravity.TOP | Gravity.END;
        fold.addView(badge, glp);
        foldIcon.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prefs.edit().putBoolean(key("open"), !isOpen()).apply();
                scrolledAway = false;
                fillPanel();
            }
        });
        row.addView(fold, new LinearLayout.LayoutParams(dp(46), dp(44)));
        section.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // The fold-under
        panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(6), dp(8), dp(6));
        panel.setBackground(new Frame(c(R.color.customColorFilterPanelFrame), dp(1.25f), dp(14), 0, 0));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(2);
        plp.bottomMargin = dp(2);
        section.addView(panel, plp);
        show();
    }

    // --- folded away until asked for ---

    // A list that is not searched keeps its count and the clearing with the filters
    private void show() {
        boolean search = (showSearch || (!searchable && showFilters));
        field.setVisibility(search ? View.VISIBLE : View.GONE);
        section.setVisibility(showFilters ? View.VISIBLE : View.GONE);
        root.setVisibility(search || showFilters ? View.VISIBLE : View.GONE);
    }

    private void toggleSearch() {
        showSearch = !showSearch;
        if (!showSearch) {
            Helper.hideKeyboard(etQuery);
            // A text that narrows the list does not stay on out of sight
            if (live && etQuery.getText().length() > 0)
                etQuery.setText("");
            root.requestFocus();
        }
        show();
        if (showSearch) {
            etQuery.requestFocus();
            Helper.showKeyboard(etQuery);
        }
    }

    private void toggleFilters() {
        showFilters = !showFilters;
        scrolledAway = false;
        if (showFilters)
            fillPanel();
        show();
    }

    // The two icons in the top bar; called whenever the options menu is prepared
    void menu(Menu menu) {
        try {
            if (searchable && menu.findItem(R.id.sk_filters_search) == null)
                menu.add(Menu.NONE, R.id.sk_filters_search, Menu.NONE, R.string.title_search)
                        .setIcon(R.drawable.twotone_search_24)
                        .setOnMenuItemClickListener(new MenuItem.OnMenuItemClickListener() {
                            @Override
                            public boolean onMenuItemClick(MenuItem item) {
                                toggleSearch();
                                return true;
                            }
                        })
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
            MenuItem filter = menu.findItem(R.id.sk_filters_filter);
            if (filter == null) {
                filter = menu.add(Menu.NONE, R.id.sk_filters_filter, Menu.NONE, R.string.sk_filters_fold);
                filter.setOnMenuItemClickListener(new MenuItem.OnMenuItemClickListener() {
                    @Override
                    public boolean onMenuItemClick(MenuItem item) {
                        toggleFilters();
                        return true;
                    }
                });
                filter.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
                menuOn = -1;
            }
            menuFilter = filter;
            menuBadge();
        } catch (Throwable ex) {
            Log.e(ex);
        }
    }

    private MenuItem menuFilter;
    private int menuOn = -1;

    private void menuBadge() {
        if (menuFilter == null)
            return;
        int on = countOn();
        if (on == menuOn)
            return;
        menuOn = on;
        Drawable icon = AppCompatResources.getDrawable(context, R.drawable.twotone_filter_alt_24);
        if (icon == null)
            return;
        menuFilter.setIcon(on == 0 ? icon
                : new LayerDrawable(new Drawable[]{icon.mutate(), new Badge(Integer.toString(on))}));
    }

    // The number of things that are on, at the upper right of the icon
    private final class Badge extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final String text;

        Badge(String text) {
            this.text = text;
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            paint.setTextAlign(Paint.Align.CENTER);
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            float r = getBounds().height() * 0.29f;
            float cx = getBounds().right - r * 0.8f;
            float cy = getBounds().top + r * 0.8f;
            paint.setColor(c(R.color.customColorFilterBadgeText));
            canvas.drawCircle(cx, cy, r * 1.18f, paint);
            paint.setColor(c(R.color.customColorFilterBadge));
            canvas.drawCircle(cx, cy, r, paint);
            paint.setColor(c(R.color.customColorFilterBadgeText));
            paint.setTextSize(r * 1.5f);
            canvas.drawText(text, cx, cy - (paint.descent() + paint.ascent()) / 2f, paint);
        }

        @Override
        public void setAlpha(int alpha) {
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private TextView mark(String text, int sp, int colorRes, int descRes) {
        TextView tv = new TextView(context);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(c(colorRes));
        tv.setPadding(dp(9), dp(6), dp(9), dp(6));
        tv.setContentDescription(context.getString(descRes));
        return tv;
    }

    // --- state ---

    private boolean isOpen() {
        return prefs.getBoolean(key("open"), false);
    }

    private boolean isAll() {
        return prefs.getBoolean(key("all"), false);
    }

    String getQuery() {
        return etQuery.getText().toString();
    }

    // Puts a text into the field without telling the screen
    void setQuery(String text) {
        quiet = true;
        etQuery.setText(text == null ? "" : text);
        quiet = false;
        marks();
        // A text that narrows the list is never out of sight
        if (live && searchable && !showSearch && etQuery.getText().length() > 0) {
            showSearch = true;
            show();
        }
    }

    // What the list shows and what there is; null where it is not known
    void setCount(Integer found, Integer total) {
        this.found = found;
        this.total = total;
        SpannableStringBuilder ssb = new SpannableStringBuilder();
        if (found != null) {
            ssb.append(NF.format(found));
            ssb.setSpan(new StyleSpan(Typeface.BOLD), 0, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ssb.setSpan(new ForegroundColorSpan(c(R.color.customColorFilterCount)),
                    0, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (total != null && (found == null || !found.equals(total) || countOn() > 0)) {
            int start = ssb.length();
            ssb.append(found == null ? NF.format(total) : " / " + NF.format(total));
            ssb.setSpan(new ForegroundColorSpan(c(found == null
                            ? R.color.customColorFilterCount : R.color.customColorFilterCountTotal)),
                    start, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (found == null)
                ssb.setSpan(new StyleSpan(Typeface.BOLD), start, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            else
                ssb.setSpan(new RelativeSizeSpan(0.85f), start, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        tvCount.setText(ssb);
    }

    // A list that is narrowed as one types: what is shown, and of how many
    // while something narrows it
    void setLiveCount(int found, int all) {
        if (countOn() == 0 && etQuery.getText().length() == 0)
            setCount(found, null);
        else
            setCount(found, all);
    }

    // Tells the screen when its list has changed
    static void follow(RecyclerView.Adapter<?> adapter, final Runnable changed) {
        adapter.registerAdapterDataObserver(new RecyclerView.AdapterDataObserver() {
            @Override
            public void onChanged() {
                changed.run();
            }

            @Override
            public void onItemRangeChanged(int positionStart, int itemCount) {
                changed.run();
            }

            @Override
            public void onItemRangeInserted(int positionStart, int itemCount) {
                changed.run();
            }

            @Override
            public void onItemRangeRemoved(int positionStart, int itemCount) {
                changed.run();
            }

            @Override
            public void onItemRangeMoved(int fromPosition, int toPosition, int itemCount) {
                changed.run();
            }
        });
    }

    private int countOn() {
        int on = 0;
        for (Group group : groups)
            for (Chip chip : group.chips)
                if (chip.on && !chip.base)
                    on++;
        return on;
    }

    private void clear() {
        setQuery("");
        if (live)
            host.onQuery("", false);
        host.onClear();
        refresh();
    }

    private void tap(Group group, Chip chip) {
        host.onChip(group, chip);
        refresh();
    }

    // Reads the filters again and shows them; what has not changed is left
    // as it stands, so that a line keeps its place while the menu is prepared
    void refresh() {
        refresh(false);
    }

    private String shown;

    private void refresh(boolean force) {
        try {
            groups = ordered(host.groups());
            StringBuilder sb = new StringBuilder();
            for (Group group : groups) {
                sb.append(group.key).append('{');
                for (Chip chip : group.chips)
                    sb.append(chip.key).append('|').append(chip.label).append('|')
                            .append(chip.on).append(chip.base).append(chip.count).append(';');
                sb.append('}');
            }
            if (force || !sb.toString().equals(shown)) {
                shown = sb.toString();
                fillRow();
                fillPanel();
            }
            fillBar();
            marks();
            setCount(found, total);
        } catch (Throwable ex) {
            Log.e(ex);
        }
    }

    private void marks() {
        int on = countOn();
        boolean text = (live && etQuery.getText().length() > 0);
        tvClear.setVisibility(on > 0 || text ? View.VISIBLE : View.GONE);
        badge.setText(Integer.toString(on));
        badge.setVisibility(on > 0 ? View.VISIBLE : View.GONE);
        menuBadge();
    }

    // --- order and pins ---

    private static List<String> csv(String value) {
        return (TextUtils.isEmpty(value)
                ? new ArrayList<String>() : new ArrayList<>(Arrays.asList(value.split(","))));
    }

    private List<Group> ordered(List<Group> in) {
        List<Group> out = new ArrayList<>();
        for (String k : csv(prefs.getString(key("groups"), null)))
            for (Group group : in)
                if (group.key.equals(k) && !out.contains(group))
                    out.add(group);
        for (Group group : in)
            if (!out.contains(group))
                out.add(group);
        // The states first, the order of the list last
        List<Group> result = new ArrayList<>();
        for (Group group : out)
            if (group.state)
                result.add(group);
        for (Group group : out)
            if (!group.state && !group.sort)
                result.add(group);
        for (Group group : out)
            if (group.sort)
                result.add(group);

        for (Group group : result) {
            List<Chip> chips = new ArrayList<>();
            for (Chip chip : group.chips)
                if (chip.fixed)
                    chips.add(chip);
            for (String k : csv(prefs.getString(key("order_" + group.key), null)))
                for (Chip chip : group.chips)
                    if (chip.key.equals(k) && !chips.contains(chip))
                        chips.add(chip);
            for (Chip chip : group.chips)
                if (!chips.contains(chip))
                    chips.add(chip);
            group.chips = chips;
        }
        return result;
    }

    private List<String> pins() {
        String stored = prefs.getString(key("pins"), null);
        return (stored == null ? new ArrayList<>(Arrays.asList(defaultPins)) : csv(stored));
    }

    private void savePins(List<String> pins) {
        prefs.edit().putString(key("pins"), TextUtils.join(",", pins)).apply();
    }

    // --- the filter row ---

    private void fillRow() {
        rowChips.removeAllViews();
        if (countOn() > 0) {
            for (Group group : groups)
                for (Chip chip : group.chips)
                    if (chip.on && !chip.base)
                        rowChips.addView(chipView(group, chip, true, false));
        } else {
            for (String pin : pins())
                for (Group group : groups)
                    for (Chip chip : group.chips)
                        if (pin.equals(group.key + ":" + chip.key))
                            rowChips.addView(chipView(group, chip, false, true));
            if (rowChips.getChildCount() == 0) {
                TextView none = SkPage.note(context, context.getString(R.string.sk_filters_none));
                none.setPadding(dp(8), dp(8), dp(8), dp(8));
                rowChips.addView(none);
            }
        }
        rowScroll.scrollTo(0, 0);
    }

    private View chipView(final Group group, final Chip chip, final boolean token, final boolean pinned) {
        int color = c(chip.colorRes);
        int inset = dp(m(M_GLOW, D_GLOW));
        boolean on = (chip.on && (token || !pinned || !chip.base));

        final TextView tv = new TextView(context);
        SpannableStringBuilder ssb = new SpannableStringBuilder(token && group.tokenRes != 0
                ? context.getString(group.tokenRes, chip.label) : chip.label);
        if (!token && !pinned && chip.count >= 0) {
            int start = ssb.length();
            ssb.append("  ").append(NF.format(chip.count));
            ssb.setSpan(new ForegroundColorSpan(color), start, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            ssb.setSpan(new StyleSpan(Typeface.BOLD), start, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (token) {
            int start = ssb.length();
            ssb.append("  ✕");
            ssb.setSpan(new ForegroundColorSpan(color), start, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        tv.setText(ssb);
        tv.setSingleLine(true);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tv.setTextColor(c(R.color.customColorFilterChipText));
        tv.setPadding(inset + dp(10), inset + dp(5), inset + dp(11), inset + dp(5));
        tv.setBackground(new Frame(color, on ? dp(m(M_FRAME, D_FRAME)) : dp(1.25f), -1,
                on ? inset : 0, inset));
        if (chip.icon != 0)
            SkWidgets.labelIcon(tv, chip.icon, color, 0);

        Tag tag = new Tag();
        tag.group = group;
        tag.chip = chip;
        tv.setTag(tag);

        tv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                tap(group, chip);
            }
        });
        tv.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                if (token || chip.fixed)
                    explain(group, chip);
                else
                    startDrag(v, group, chip, pinned);
                return true;
            }
        });
        return tv;
    }

    // --- the fold-under ---

    private void fillPanel() {
        boolean open = isOpen();
        foldIcon.setImageResource(open ? R.drawable.twotone_expand_less_24 : R.drawable.twotone_expand_more_24);
        foldIcon.setBackground(new Frame(c(R.color.customColorFilterChipFrame),
                open ? dp(m(M_FRAME, D_FRAME)) : dp(1.25f), -1, 0, dp(3)));
        panel.removeAllViews();
        lineChips.clear();
        panel.setVisibility(open && !scrolledAway ? View.VISIBLE : View.GONE);
        if (!open)
            return;

        final boolean all = isAll();

        // The headings are as wide as the widest of them
        int heading = 0;
        List<TextView> headings = new ArrayList<>();
        for (final Group group : groups) {
            TextView tv = new TextView(context);
            tv.setText(group.label);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setTextColor(c(group.colorRes));
            tv.setPadding(dp(4), dp(8), dp(8), dp(8));
            if (group.icon != 0)
                SkWidgets.labelIcon(tv, group.icon, c(group.colorRes), 0);
            tv.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            heading = Math.max(heading, tv.getMeasuredWidth());
            headings.add(tv);
        }
        heading = Math.min(heading, dp(150));

        for (int i = 0; i < groups.size(); i++) {
            final Group group = groups.get(i);
            final LinearLayout line = new LinearLayout(context);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(all ? Gravity.TOP : Gravity.CENTER_VERTICAL);
            line.setTag(group);

            TextView tv = headings.get(i);
            line.addView(tv, new LinearLayout.LayoutParams(heading, ViewGroup.LayoutParams.WRAP_CONTENT));
            tv.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    if (group.state || group.sort)
                        explain(group, null);
                    else
                        startDrag(line, group, null, false);
                    return true;
                }
            });

            final ViewGroup chips;
            View chosen = null;
            if (all) {
                chips = new SkPage.Flow(context, 0, 0);
                line.addView(chips, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            } else {
                final HorizontalScrollView scroll = new HorizontalScrollView(context);
                scroll.setHorizontalScrollBarEnabled(false);
                LinearLayout inner = new LinearLayout(context);
                inner.setOrientation(LinearLayout.HORIZONTAL);
                scroll.addView(inner, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                line.addView(scroll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                chips = inner;
            }
            for (Chip chip : group.chips) {
                View view = chipView(group, chip, false, false);
                chips.addView(view);
                if (chip.on && chosen == null)
                    chosen = view;
            }
            lineChips.put(group.key, chips);

            // Each line opens at its chosen chip
            if (!all && chosen != null) {
                final View target = chosen;
                chips.post(new Runnable() {
                    @Override
                    public void run() {
                        if (chips.getParent() instanceof HorizontalScrollView)
                            ((HorizontalScrollView) chips.getParent())
                                    .scrollTo(Math.max(0, target.getLeft() - dp(4)), 0);
                    }
                });
            }

            panel.addView(line, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        // The foot: the size, a line of help, the clearing
        View rule = new View(context);
        rule.setBackgroundColor(ColorUtils.setAlphaComponent(c(R.color.customColorFilterPanelFrame), 90));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        rlp.setMargins(dp(4), dp(4), dp(4), dp(4));
        panel.addView(rule, rlp);

        LinearLayout foot = new LinearLayout(context);
        foot.setOrientation(LinearLayout.HORIZONTAL);
        foot.setGravity(Gravity.CENTER_VERTICAL);

        foot.addView(footPill((all ? "⌃  " : "⌄  ") + context.getString(
                all ? R.string.sk_filters_less : R.string.sk_filters_all), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prefs.edit().putBoolean(key("all"), !all).apply();
                fillPanel();
            }
        }));

        TextView help = SkPage.note(context, context.getString(R.string.sk_filters_help));
        help.setTextColor(c(R.color.customColorFilterHelp));
        help.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        help.setPadding(dp(10), 0, dp(10), 0);
        foot.addView(help, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        foot.addView(footPill("✕  " + context.getString(R.string.sk_filters_clear), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                clear();
            }
        }));
        panel.addView(foot, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private TextView footPill(CharSequence text, View.OnClickListener onClick) {
        TextView tv = new TextView(context);
        tv.setText(text);
        tv.setSingleLine(true);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTextColor(c(R.color.customColorFilterChipText));
        tv.setPadding(dp(12), dp(5), dp(13), dp(5));
        tv.setBackground(new Frame(c(R.color.customColorFilterChipFrame), dp(1.25f), -1, 0, 0));
        tv.setOnClickListener(onClick);
        return tv;
    }

    // Folds the open fold-under away while the list is scrolled down, and
    // brings it back when the list is scrolled up
    void attach(RecyclerView list) {
        if (list == null)
            return;
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            private int travelled;

            @Override
            public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                if (dy == 0 || !isOpen() || !showFilters)
                    return;
                if ((dy > 0) != (travelled > 0))
                    travelled = 0;
                travelled += dy;
                boolean away;
                if (travelled > dp(24) && rv.canScrollVertically(-1))
                    away = true;
                else if (travelled < -dp(24) || !rv.canScrollVertically(-1))
                    away = false;
                else
                    return;
                if (away != scrolledAway) {
                    scrolledAway = away;
                    travelled = 0;
                    panel.setVisibility(away ? View.GONE : View.VISIBLE);
                }
            }
        });
    }

    // --- the share bar ---

    private void fillBar() {
        Group states = null;
        for (Group group : groups)
            if (group.state)
                states = group;
        List<Chip> segments = new ArrayList<>();
        Chip all = null;
        if (states != null)
            for (Chip chip : states.chips)
                if (chip.fixed)
                    all = chip;
                else if (chip.count > 0)
                    segments.add(chip);
        if (all == null || segments.size() < 2) {
            bar.setVisibility(View.GONE);
            return;
        }
        bar.set(states, all, segments);
        bar.setVisibility(View.VISIBLE);
    }

    private final class Bar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final GestureDetector detector;
        private Group group;
        private Chip all;
        private List<Chip> segments = new ArrayList<>();
        private float[] edges = new float[0];

        Bar(Context context) {
            super(context);
            detector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onDown(MotionEvent e) {
                    return true;
                }

                @Override
                public boolean onSingleTapUp(MotionEvent e) {
                    int i = at(e.getX());
                    if (i >= 0) {
                        Chip chip = segments.get(i);
                        tap(group, chip.on ? all : chip);
                    }
                    return true;
                }

                @Override
                public void onLongPress(MotionEvent e) {
                    int i = at(e.getX());
                    if (i >= 0)
                        bubble(segments.get(i), (edges[i * 2] + edges[i * 2 + 1]) / 2f);
                }
            });
        }

        void set(Group group, Chip all, List<Chip> segments) {
            this.group = group;
            this.all = all;
            this.segments = segments;
            invalidate();
        }

        private int at(float x) {
            for (int i = 0; i < segments.size() && i * 2 + 1 < edges.length; i++)
                if (x >= edges[i * 2] - dp(3) && x <= edges[i * 2 + 1] + dp(3))
                    return i;
            return -1;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            return detector.onTouchEvent(event);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int n = segments.size();
            if (n == 0)
                return;
            float gap = dp(4);
            float avail = getWidth() - gap * (n - 1);
            float smallest = Math.min(dp(22), avail / n);
            long sum = 0;
            for (Chip chip : segments)
                sum += chip.count;
            float[] width = new float[n];
            float used = 0;
            for (int i = 0; i < n; i++) {
                width[i] = Math.max(smallest, avail * segments.get(i).count / sum);
                used += width[i];
            }
            // What the smallest width took is given up by the wide ones
            float over = used - avail;
            if (over > 0) {
                float wide = 0;
                for (int i = 0; i < n; i++)
                    if (width[i] > smallest)
                        wide += width[i] - smallest;
                for (int i = 0; i < n; i++)
                    if (width[i] > smallest && wide > 0)
                        width[i] -= over * (width[i] - smallest) / wide;
            }

            boolean any = false;
            for (Chip chip : segments)
                any = any || chip.on;

            float h = dp(m(M_BAR, D_BAR));
            float glow = dp(m(M_GLOW, D_GLOW));
            int dim = Math.round(255 * m(M_DIM, D_DIM) / 100f);
            float cy = getHeight() / 2f;
            edges = new float[n * 2];
            float x = 0;
            for (int i = 0; i < n; i++) {
                Chip chip = segments.get(i);
                int color = c(chip.colorRes);
                float half = (chip.on ? h : h / 2f);
                paint.setColor(any && !chip.on ? ColorUtils.setAlphaComponent(color, dim) : color);
                if (chip.on && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                    paint.setShadowLayer(glow, 0, 0, color);
                else
                    paint.clearShadowLayer();
                rect.set(x, cy - half, x + width[i], cy + half);
                canvas.drawRoundRect(rect, half, half, paint);
                edges[i * 2] = x;
                edges[i * 2 + 1] = x + width[i];
                x += width[i] + gap;
            }
        }
    }

    // Held, a segment says what it is
    private void bubble(Chip chip, float x) {
        int color = c(chip.colorRes);
        TextView tv = new TextView(context);
        SpannableStringBuilder ssb = new SpannableStringBuilder(chip.label);
        int start = ssb.length();
        ssb.append("  ").append(NF.format(chip.count));
        ssb.setSpan(new StyleSpan(Typeface.BOLD), start, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ssb.setSpan(new ForegroundColorSpan(color), start, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        tv.setText(ssb);
        tv.setSingleLine(true);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTextColor(c(R.color.customColorFilterChipText));
        tv.setPadding(dp(12), dp(6), dp(13), dp(6));
        tv.setBackground(SkWidgets.panel(context, c(R.color.customColorBackground), color, 1.25f, 100));
        if (chip.icon != 0)
            SkWidgets.labelIcon(tv, chip.icon, color, 0);
        tv.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        final PopupWindow popup = new PopupWindow(tv,
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        popup.setTouchable(false);
        try {
            int left = Math.round(x - tv.getMeasuredWidth() / 2f);
            left = Math.max(0, Math.min(left, bar.getWidth() - tv.getMeasuredWidth()));
            popup.showAsDropDown(bar, left, dp(2));
        } catch (Throwable ex) {
            return;
        }
        bar.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    if (popup.isShowing())
                        popup.dismiss();
                } catch (Throwable ignored) {
                }
            }
        }, 2500L);
    }

    // --- dragging ---

    private void startDrag(View view, Group group, Chip chip, boolean fromRow) {
        Drag d = new Drag();
        d.view = view;
        d.group = group;
        d.chip = chip;
        d.fromRow = fromRow;
        View.DragShadowBuilder shadow = new View.DragShadowBuilder(view);
        boolean started;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N)
            started = view.startDragAndDrop(null, shadow, d, 0);
        else
            started = view.startDrag(null, shadow, d, 0);
        if (started) {
            drag = d;
            view.setAlpha(0.3f);
        } else
            explain(group, chip);
    }

    private static boolean over(View view, int sx, int sy) {
        if (view == null || !view.isShown())
            return false;
        int[] at = new int[2];
        view.getLocationOnScreen(at);
        return (sx >= at[0] && sx < at[0] + view.getWidth() &&
                sy >= at[1] && sy < at[1] + view.getHeight());
    }

    private static View childUnder(ViewGroup parent, int sx, int sy) {
        for (int i = 0; i < parent.getChildCount(); i++)
            if (over(parent.getChildAt(i), sx, sy))
                return parent.getChildAt(i);
        return null;
    }

    // The chips and the lines move under the finger, as on the UI page
    private void give(ViewGroup parent, View target) {
        if (target == null || target == drag.view) {
            drag.lastTarget = null;
            return;
        }
        if (target == drag.lastTarget)
            return;
        int at = parent.indexOfChild(target);
        parent.removeView(drag.view);
        parent.addView(drag.view, Math.min(at, parent.getChildCount()));
        drag.lastTarget = target;
        drag.moved = true;
    }

    private boolean onDrag(DragEvent event) {
        if (drag == null)
            return false;
        switch (event.getAction()) {
            case DragEvent.ACTION_DRAG_LOCATION:
                if (Float.isNaN(drag.startX)) {
                    drag.startX = event.getX();
                    drag.startY = event.getY();
                } else if (Math.hypot(event.getX() - drag.startX, event.getY() - drag.startY) > dp(12))
                    drag.moved = true;

                int[] at = new int[2];
                root.getLocationOnScreen(at);
                int sx = at[0] + Math.round(event.getX());
                int sy = at[1] + Math.round(event.getY());

                if (drag.chip == null) {
                    // A group line: among the lines, never past the states or the order
                    View target = null;
                    for (int i = 0; i < panel.getChildCount(); i++) {
                        View child = panel.getChildAt(i);
                        if (child.getTag() instanceof Group && over(child, sx, sy)) {
                            Group group = (Group) child.getTag();
                            if (!group.state && !group.sort)
                                target = child;
                        }
                    }
                    give(panel, target);
                } else {
                    drag.overRow = over(row, sx, sy);
                    drag.overPanel = over(panel, sx, sy);
                    row.setBackground(drag.overRow && !drag.fromRow
                            ? new Frame(c(R.color.customColorFilterChipFrame), dp(1.25f), dp(14), 0, 0) : null);
                    ViewGroup chips = (drag.fromRow ? rowChips : lineChips.get(drag.group.key));
                    if (chips != null && over((View) (chips.getParent() instanceof HorizontalScrollView
                            ? chips.getParent() : chips), sx, sy)) {
                        View target = childUnder(chips, sx, sy);
                        if (target != null && target.getTag() instanceof Tag && ((Tag) target.getTag()).chip.fixed)
                            target = null;
                        give(chips, target);
                    }
                }
                return true;

            case DragEvent.ACTION_DRAG_ENDED:
                final Drag d = drag;
                drag = null;
                d.view.setAlpha(1f);
                row.setBackground(null);
                if (!d.moved)
                    explain(d.group, d.chip);
                else if (d.chip == null) {
                    List<String> keys = new ArrayList<>();
                    for (int i = 0; i < panel.getChildCount(); i++)
                        if (panel.getChildAt(i).getTag() instanceof Group)
                            keys.add(((Group) panel.getChildAt(i).getTag()).key);
                    prefs.edit().putString(key("groups"), TextUtils.join(",", keys)).apply();
                } else {
                    String pin = d.group.key + ":" + d.chip.key;
                    List<String> pins = pins();
                    if (d.fromRow) {
                        if (d.overPanel && !d.overRow)
                            pins.remove(pin); // carried back down
                        else {
                            pins.clear();
                            for (int i = 0; i < rowChips.getChildCount(); i++)
                                if (rowChips.getChildAt(i).getTag() instanceof Tag) {
                                    Tag tag = (Tag) rowChips.getChildAt(i).getTag();
                                    pins.add(tag.group.key + ":" + tag.chip.key);
                                }
                        }
                        savePins(pins);
                    } else {
                        if (d.overRow && !pins.contains(pin)) {
                            pins.add(pin); // carried up into the row
                            savePins(pins);
                        }
                        ViewGroup chips = lineChips.get(d.group.key);
                        if (chips != null) {
                            List<String> keys = new ArrayList<>();
                            for (int i = 0; i < chips.getChildCount(); i++)
                                if (chips.getChildAt(i).getTag() instanceof Tag)
                                    keys.add(((Tag) chips.getChildAt(i).getTag()).chip.key);
                            prefs.edit().putString(key("order_" + d.group.key), TextUtils.join(",", keys)).apply();
                        }
                    }
                }
                root.post(new Runnable() {
                    @Override
                    public void run() {
                        refresh(true);
                    }
                });
                return true;

            default:
                return true;
        }
    }

    // Held and let go, a chip says what it does
    private void explain(Group group, Chip chip) {
        CharSequence title = (chip == null ? group.label : chip.label);
        StringBuilder sb = new StringBuilder();
        if (chip != null) {
            if (chip.help != null)
                sb.append(chip.help);
            else if (chip.fixed && group.state)
                sb.append(context.getString(R.string.sk_filters_help_all));
            else if (group.helpRes != 0)
                sb.append(context.getString(group.helpRes, chip.label));
            sb.append("\n\n");
        }
        sb.append(context.getString(chip == null
                ? R.string.sk_filters_help_group : R.string.sk_filters_help_drag));
        try {
            new AlertDialog.Builder(context)
                    .setTitle(title)
                    .setMessage(sb)
                    .setPositiveButton(android.R.string.ok, null)
                    .setNeutralButton(R.string.sk_filters_ui, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            context.startActivity(new Intent(context, ActivitySetup.class)
                                    .putExtra("tab", "ui"));
                        }
                    })
                    .show();
        } catch (Throwable ex) {
            Log.e(ex);
        }
    }

    // --- the frame: an outline, never a fill; a soft glow when it is on ---

    static final class Frame extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final float width;
        private final float radius;
        private final float inset;

        // width 0 fills the shape (the badge); radius under zero is a pill
        Frame(int color, float width, float radius, float glow, float inset) {
            this.width = width;
            this.radius = radius;
            this.inset = inset;
            paint.setColor(color);
            if (width > 0) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(width);
            } else
                paint.setStyle(Paint.Style.FILL);
            if (glow > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                paint.setShadowLayer(glow, 0, 0, color);
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            rect.set(getBounds());
            rect.inset(inset + width / 2f, inset + width / 2f);
            float r = (radius < 0 ? rect.height() / 2f : radius);
            canvas.drawRoundRect(rect, r, r, paint);
        }

        @Override
        public void setAlpha(int alpha) {
        }

        @Override
        public void setColorFilter(ColorFilter filter) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
