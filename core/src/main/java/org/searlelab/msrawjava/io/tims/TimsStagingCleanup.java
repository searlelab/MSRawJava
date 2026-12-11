package org.searlelab.msrawjava.io.tims;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;

/** Runs in a separate JVM so it can clean up after the application is forcibly stopped. */
public final class TimsStagingCleanup {
	private TimsStagingCleanup() {}

	public static void main(String[] args) throws IOException {
		Path root=Files.createTempDirectory(Path.of(args[0]), "msraw-tims-");
		try {
			DataOutputStream ready=new DataOutputStream(System.out);
			ready.writeUTF(root.toString());
			ready.flush();
			// The application retains the only write end of this pipe.
			System.in.read();
		} finally {
			for (int attempt=0; ; attempt++) {
				try {
					deleteTree(root);
					break;
				} catch (IOException failure) {
					// Process exit can close the pipe before Windows releases mapped files.
					if (attempt==99) throw failure;
					try {
						Thread.sleep(100);
					} catch (InterruptedException interrupted) {
						Thread.currentThread().interrupt();
						throw failure;
					}
				}
			}
		}
	}

	static void deleteTree(Path root) throws IOException {
		if (root==null||Files.notExists(root)) return;
		Files.walkFileTree(root, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
				Files.deleteIfExists(path);
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult postVisitDirectory(Path path, IOException failure) throws IOException {
				if (failure!=null) throw failure;
				Files.deleteIfExists(path);
				return FileVisitResult.CONTINUE;
			}
		});
	}
}
