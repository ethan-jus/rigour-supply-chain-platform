package com.rigour.merchant.application.service;

/** Numbered directory lists and legacy cursor requests are mutually exclusive. */
public final class DirectoryPaging {
    private DirectoryPaging() {}

    public static boolean valid(Integer page, int size, String cursor) {
        if (size < 1) return false;
        if (page != null) return page >= 1 && size <= 200 && cursor == null;
        return size <= 50 && (cursor == null || cursor.length() <= 512);
    }

    public static long offset(Integer page, int size) {
        return page == null ? 0 : (page - 1L) * size;
    }
}
