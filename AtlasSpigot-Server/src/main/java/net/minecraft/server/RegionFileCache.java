package net.minecraft.server;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.Iterator;
import java.util.Map;


public class RegionFileCache {

	// AtlasSpigot - least recently used first (access order)
	public static final Map<File, RegionFile> a = new java.util.LinkedHashMap<>(16, 0.75F, true); // Spigot - private -> public
	private static final int MAX_OPEN = 256;

	// PaperSpigot start
	public static synchronized RegionFile a(File file, int i, int j) {
		return a(file, i, j, true);
	}

	public static synchronized RegionFile a(File file, int i, int j, boolean create) {
		// PaperSpigot end
		File file1 = new File(file, "region");
		File file2 = new File(file1, "r." + (i >> 5) + "." + (j >> 5) + ".mca");
		RegionFile regionfile = RegionFileCache.a.get(file2);

		if (regionfile != null) {
			return regionfile;
		} else {
			if (!create && !file2.exists()) {
				return null;
			} // PaperSpigot
			if (!file1.exists()) {
				file1.mkdirs();
			}

			// AtlasSpigot - close only the least recently used file. Closing all of them
			// also closed the one the File IO thread was writing to: that save was lost.
			if (RegionFileCache.a.size() >= MAX_OPEN) {
				Iterator<RegionFile> eldest = RegionFileCache.a.values().iterator();
				RegionFile unused = eldest.next();
				eldest.remove();
				try {
					unused.c();
				} catch (IOException ioexception) {
					ioexception.printStackTrace();
				}
			}

			RegionFile regionfile1 = new RegionFile(file2);

			RegionFileCache.a.put(file2, regionfile1);
			return regionfile1;
		}
	}

	public static synchronized void a() {
		Iterator iterator = RegionFileCache.a.values().iterator();

		while (iterator.hasNext()) {
			RegionFile regionfile = (RegionFile) iterator.next();

			try {
				if (regionfile != null) {
					regionfile.c();
				}
			} catch (IOException ioexception) {
				ioexception.printStackTrace();
			}
		}

		RegionFileCache.a.clear();
	}

	public static DataInputStream c(File file, int i, int j) {
		RegionFile regionfile = a(file, i, j);

		return regionfile.a(i & 31, j & 31);
	}

	public static DataOutputStream d(File file, int i, int j) {
		RegionFile regionfile = a(file, i, j);

		return regionfile.b(i & 31, j & 31);
	}
}
