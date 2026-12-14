/*
 * Copyright (C) 2026 GraphiumOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.providers.calendar;

import static android.ext.calscopes.CalendarScope.TYPE_CALENDAR;
import static android.ext.calscopes.CalendarScope.TYPE_EVENT;

import android.Manifest;
import android.annotation.Nullable;
import android.content.ContentProvider;
import android.content.IContentProvider;
import android.content.pm.GosPackageState;
import android.content.pm.GosPackageStateFlag;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteQueryBuilder;
import android.ext.calscopes.CalendarScopesApi;
import android.ext.calscopes.CalendarScopesStorage;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.provider.BaseColumns;
import android.provider.CalendarContract;
import android.provider.CalendarContract.Attendees;
import android.provider.CalendarContract.Calendars;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.ExtendedProperties;
import android.provider.CalendarContract.Instances;
import android.provider.CalendarContract.Reminders;
import android.text.TextUtils;
import android.util.ArraySet;
import android.util.Log;
import android.util.LongArray;

import com.android.internal.app.RedirectedContentProvider;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Calendar provider for apps that have Calendar Scopes enabled. It returns only the calendars and
 * events that the user has allowed, and is read-only: writes are silently ignored by
 * {@link RedirectedContentProvider}.
 *
 * <p>The caller's projection, selection and sort order are never passed to CalendarProvider2.
 * Rows that the caller is allowed to see are fetched with a fixed query, copied into a private
 * in-memory database, and the caller's query is run against that copy only. This way, a crafted
 * selection (e.g. a subquery) can't learn anything about rows that the caller isn't allowed to
 * see.
 */
public class ScopedCalendarProvider extends RedirectedContentProvider {

    @Override
    public boolean onCreate() {
        TAG = "ScopedCalendarProvider";
        authorityOverride = CalendarContract.AUTHORITY;

        super.onCreate();
        return true;
    }

    private volatile ContentProvider cachedCalendarProvider;

    ContentProvider calendarProvider() {
        ContentProvider res = cachedCalendarProvider;
        if (res != null) {
            return res;
        }
        synchronized (this) {
            res = cachedCalendarProvider;
            if (res == null) {
                IContentProvider iprovider = requireContext().getContentResolver()
                        .acquireProvider(CalendarContract.AUTHORITY);
                res = Objects.requireNonNull(
                        ContentProvider.coerceToLocalContentProvider(iprovider));
                cachedCalendarProvider = res;
            }
            return res;
        }
    }

    private static void checkAccess(GosPackageState ps) {
        if (!ps.hasFlag(GosPackageStateFlag.CALENDAR_SCOPES_ENABLED)) {
            throw new SecurityException();
        }
    }

    private GosPackageState getCallerGosPackageState() {
        return GosPackageState.get(Objects.requireNonNull(getCallingPackage()),
                requireContext().getUser());
    }

    /** Which rows of a supported URI the caller may see, and how they are matched. */
    private enum Table {
        CALENDARS(BaseColumns._ID),
        EVENTS(BaseColumns._ID),
        INSTANCES(Instances.EVENT_ID),
        ATTENDEES(Attendees.EVENT_ID),
        REMINDERS(Reminders.EVENT_ID),
        EXTENDED_PROPERTIES(ExtendedProperties.EVENT_ID);

        final String idColumn;

        Table(String idColumn) {
            this.idColumn = idColumn;
        }
    }

    /** A supported URI, rebuilt from known-safe parts. */
    private record SanitizedUri(Uri uri, Table table) {}

    @Override
    public Cursor queryInner(Uri uri, @Nullable String[] projection, @Nullable String selection,
                             @Nullable String[] selectionArgs, @Nullable String sortOrder) {
        GosPackageState callerPackageState = getCallerGosPackageState();
        checkAccess(callerPackageState);

        CalendarScopesStorage storage = CalendarScopesStorage.deserialize(callerPackageState);
        SanitizedUri sanitized = sanitizeUri(uri);

        // computed with cleared calling identity: the caller doesn't have access to
        // CalendarProvider2
        MatrixCursor allowedRows = Binder.withCleanCallingIdentity(() -> {
            if (sanitized == null) {
                return null;
            }
            AllowedIds allowed = getAllowedIds(storage);
            long[] ids = sanitized.table == Table.CALENDARS
                    ? allowed.calendarIds : allowed.eventIds;
            try (Cursor c = calendarProvider().query(sanitized.uri, null, null, null, null)) {
                if (c == null) {
                    return null;
                }
                return filterRows(c, sanitized.table.idColumn, ids);
            }
        });

        Cursor res;
        if (allowedRows == null) {
            // unsupported URI: an empty cursor with the columns that the caller asked for
            res = new MatrixCursor(projection != null ? projection : new String[] { "_id" });
        } else {
            try (allowedRows) {
                res = queryInMemory(allowedRows, projection, selection, selectionArgs, sortOrder);
            }
        }
        res.setNotificationUri(requireContext().getContentResolver(), CalendarContract.CONTENT_URI);
        return res;
    }

    /**
     * Rebuilds the URI from known-safe parts. Query parameters are dropped, notably
     * caller_is_syncadapter and the account parameters that come with it.
     *
     * @return null for unsupported URIs
     */
    @Nullable
    private static SanitizedUri sanitizeUri(Uri uri) {
        List<String> s = uri.getPathSegments();
        var b = new Uri.Builder().scheme("content").authority(CalendarContract.AUTHORITY);
        int n = s.size();
        if (n == 0) {
            return null;
        }
        String first = s.get(0);
        Table table = switch (first) {
            case "calendars" -> Table.CALENDARS;
            case "events" -> Table.EVENTS;
            case "attendees" -> Table.ATTENDEES;
            case "reminders" -> Table.REMINDERS;
            case "extendedproperties" -> Table.EXTENDED_PROPERTIES;
            case "instances" -> Table.INSTANCES;
            default -> null;
        };
        if (table == null) {
            return null;
        }
        b.appendPath(first);

        if (table == Table.INSTANCES) {
            // instances/when/<begin>/<end>, instances/whenbyday/<begin>/<end>,
            // instances/search/<begin>/<end>/<query>, instances/searchbyday/<begin>/<end>/<query>
            if (n < 4) {
                return null;
            }
            String kind = s.get(1);
            boolean search = "search".equals(kind) || "searchbyday".equals(kind);
            boolean when = "when".equals(kind) || "whenbyday".equals(kind);
            if (!(when && n == 4) && !(search && n == 5)) {
                return null;
            }
            if (!isNumber(s.get(2)) || !isNumber(s.get(3))) {
                return null;
            }
            b.appendPath(kind).appendPath(s.get(2)).appendPath(s.get(3));
            if (search) {
                b.appendPath(s.get(4));
            }
            return new SanitizedUri(b.build(), table);
        }

        if (n == 2 && TextUtils.isDigitsOnly(s.get(1))) {
            b.appendPath(s.get(1));
        } else if (n != 1) {
            return null;
        }
        return new SanitizedUri(b.build(), table);
    }

    private static boolean isNumber(String s) {
        try {
            Long.parseLong(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    record AllowedIds(long[] calendarIds, long[] eventIds) {}

    /**
     * Allowed calendars are the TYPE_CALENDAR scopes and the calendars of TYPE_EVENT scopes.
     * Allowed events are the events of TYPE_CALENDAR scopes and the TYPE_EVENT scopes.
     * Must be called with cleared calling identity.
     */
    AllowedIds getAllowedIds(CalendarScopesStorage storage) {
        long[] scopeCalendars = storage.getIds(TYPE_CALENDAR);
        long[] scopeEvents = storage.getIds(TYPE_EVENT);

        var calendarIds = new ArraySet<Long>();
        var eventIds = new LongArray();
        for (long id : scopeCalendars) {
            calendarIds.add(id);
        }

        String[] proj = { BaseColumns._ID, Events.CALENDAR_ID };
        if (scopeCalendars.length != 0) {
            String sel = Events.CALENDAR_ID + inList(scopeCalendars);
            try (Cursor c = calendarProvider().query(Events.CONTENT_URI, proj, sel, null, null)) {
                if (c != null) {
                    c.moveToPosition(-1);
                    while (c.moveToNext()) {
                        eventIds.add(c.getLong(0));
                    }
                }
            }
        }
        if (scopeEvents.length != 0) {
            String sel = BaseColumns._ID + inList(scopeEvents);
            try (Cursor c = calendarProvider().query(Events.CONTENT_URI, proj, sel, null, null)) {
                if (c != null) {
                    c.moveToPosition(-1);
                    while (c.moveToNext()) {
                        eventIds.add(c.getLong(0));
                        calendarIds.add(c.getLong(1));
                    }
                }
            }
        }

        long[] cals = new long[calendarIds.size()];
        for (int i = 0; i < cals.length; ++i) {
            cals[i] = calendarIds.valueAt(i);
        }
        if (DEBUG) {
            Log.d(TAG, "allowed calendars " + Arrays.toString(cals)
                    + ", events " + Arrays.toString(eventIds.toArray()));
        }
        return new AllowedIds(cals, eventIds.toArray());
    }

    /** Returns " IN (id1,id2,...)" built from numeric IDs only. */
    static String inList(long[] ids) {
        var sb = new StringBuilder(" IN (");
        for (int i = 0; i < ids.length; ++i) {
            if (i != 0) {
                sb.append(',');
            }
            sb.append(ids[i]);
        }
        return sb.append(')').toString();
    }

    /** Copies the rows of {@code c} whose {@code idColumn} value is in {@code allowedIds}. */
    private static MatrixCursor filterRows(Cursor c, String idColumn, long[] allowedIds) {
        String[] columns = c.getColumnNames();
        var mc = new MatrixCursor(columns);
        int idIdx = c.getColumnIndex(idColumn);
        if (idIdx < 0 || allowedIds.length == 0) {
            return mc;
        }
        long[] sorted = allowedIds.clone();
        Arrays.sort(sorted);

        Object[] row = new Object[columns.length];
        // the provider is called directly, not through Binder: the cursor position might have
        // been moved by the provider
        c.moveToPosition(-1);
        while (c.moveToNext()) {
            if (c.isNull(idIdx) || Arrays.binarySearch(sorted, c.getLong(idIdx)) < 0) {
                continue;
            }
            for (int i = 0; i < columns.length; ++i) {
                row[i] = getValue(c, i);
            }
            mc.addRow(row);
        }
        return mc;
    }

    private static Object getValue(Cursor c, int i) {
        return switch (c.getType(i)) {
            case Cursor.FIELD_TYPE_INTEGER -> Long.valueOf(c.getLong(i));
            case Cursor.FIELD_TYPE_FLOAT -> Double.valueOf(c.getDouble(i));
            case Cursor.FIELD_TYPE_STRING -> c.getString(i);
            case Cursor.FIELD_TYPE_BLOB -> c.getBlob(i);
            default -> null;
        };
    }

    private static final String MEM_TABLE = "scoped";

    /**
     * Runs the caller's query on a private in-memory copy of the allowed rows. The copy is the
     * only table in that database.
     */
    private Cursor queryInMemory(MatrixCursor rows, @Nullable String[] projection,
            @Nullable String selection, @Nullable String[] selectionArgs,
            @Nullable String sortOrder) {
        String[] columns = rows.getColumnNames();
        try (SQLiteDatabase db = SQLiteDatabase.create(null)) {
            var create = new StringBuilder("CREATE TABLE " + MEM_TABLE + " (");
            for (int i = 0; i < columns.length; ++i) {
                if (i != 0) {
                    create.append(',');
                }
                create.append('"').append(columns[i].replace("\"", "\"\"")).append('"');
            }
            create.append(')');
            db.execSQL(create.toString());

            var insert = new StringBuilder("INSERT INTO " + MEM_TABLE + " VALUES (");
            for (int i = 0; i < columns.length; ++i) {
                insert.append(i == 0 ? "?" : ",?");
            }
            insert.append(')');
            String insertSql = insert.toString();

            db.beginTransaction();
            try {
                Object[] values = new Object[columns.length];
                rows.moveToPosition(-1);
                while (rows.moveToNext()) {
                    for (int i = 0; i < columns.length; ++i) {
                        values[i] = getValue(rows, i);
                    }
                    db.execSQL(insertSql, values);
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }

            var qb = new SQLiteQueryBuilder();
            qb.setTables(MEM_TABLE);
            qb.setStrict(true);
            qb.setStrictGrammar(true);
            try (Cursor c = qb.query(db, projection, selection, selectionArgs, null, null,
                    sortOrder)) {
                // copy out: the database is closed when this method returns
                String[] resColumns = c.getColumnNames();
                var res = new MatrixCursor(resColumns, c.getCount());
                Object[] row = new Object[resColumns.length];
                while (c.moveToNext()) {
                    for (int i = 0; i < resColumns.length; ++i) {
                        row[i] = getValue(c, i);
                    }
                    res.addRow(row);
                }
                return res;
            }
        }
    }

    private void checkCalendarScopesUiCaller() {
        // UI is implemented in PermissionController
        requireContext().enforceCallingPermission(Manifest.permission.GRANT_RUNTIME_PERMISSIONS,
                null);
    }

    @Nullable
    @Override
    public Bundle call(String method, @Nullable String arg, @Nullable Bundle extras) {
        Bundle superRes = super.call(method, arg, extras);

        switch (method) {
            case CalendarScopesApi.METHOD_GET_VIEW_MODEL: {
                checkCalendarScopesUiCaller();
                Objects.requireNonNull(arg);
                return Binder.withCleanCallingIdentity(() ->
                        CalendarScopesUiHelper.getAppScopesViewModel(this, arg));
            }
            case CalendarScopesApi.METHOD_GET_CALENDARS: {
                checkCalendarScopesUiCaller();
                return Binder.withCleanCallingIdentity(() ->
                        CalendarScopesUiHelper.getCalendars(this));
            }
            case CalendarScopesApi.METHOD_GET_UPCOMING_EVENTS: {
                checkCalendarScopesUiCaller();
                return Binder.withCleanCallingIdentity(() ->
                        CalendarScopesUiHelper.getUpcomingEvents(this));
            }
        }

        return superRes;
    }
}
