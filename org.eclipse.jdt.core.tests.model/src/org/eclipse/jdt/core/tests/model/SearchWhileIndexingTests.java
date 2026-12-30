/*******************************************************************************
 * Copyright (c) 2026 vogella GmbH and others.
 *
 * This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License 2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *     Lars Vogel - initial API and implementation
 *******************************************************************************/
package org.eclipse.jdt.core.tests.model;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import junit.framework.Test;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IPath;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.Path;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.search.IJavaSearchConstants;
import org.eclipse.jdt.core.search.IJavaSearchScope;
import org.eclipse.jdt.core.search.SearchEngine;
import org.eclipse.jdt.core.search.SearchMatch;
import org.eclipse.jdt.core.search.SearchParticipant;
import org.eclipse.jdt.core.search.SearchPattern;
import org.eclipse.jdt.core.search.SearchRequestor;
import org.eclipse.jdt.internal.core.JavaModelManager;
import org.eclipse.jdt.internal.core.search.indexing.IndexManager;
import org.eclipse.jdt.internal.core.search.indexing.IndexRequest;

/**
 * Tests which indexing requests a search waits for.
 */
public class SearchWhileIndexingTests extends ModifyingResourceTests {

	private static final IPath OTHER = new Path("/Other");

	private IndexManager indexManager;
	private final CountDownLatch otherStarted = new CountDownLatch(1);
	private final CountDownLatch finishFirst = new CountDownLatch(1);
	private final CountDownLatch finishAll = new CountDownLatch(1);

	public static Test suite() {
		return buildModelTestSuite(SearchWhileIndexingTests.class);
	}

	public SearchWhileIndexingTests(String name) {
		super(name);
	}

	@Override
	protected void setUp() throws Exception {
		this.indexDisabledForTest = false;
		super.setUp();
		this.indexManager = JavaModelManager.getIndexManager();
		createJavaProject("P", new String[] { "src" }, new String[] { "JCL_LIB" }, "bin");
		createJavaProject("Other", new String[] { "src" }, new String[] { "JCL_LIB" }, "bin");
		createFolder("/P/src/p");
		createFile("/P/src/p/X.java", "package p;\npublic class X {\n}\n");
		waitUntilIndexesReady();
	}

	@Override
	protected void tearDown() throws Exception {
		this.finishFirst.countDown();
		this.finishAll.countDown();
		deleteProjects(new String[] { "P", "Other" });
		super.tearDown();
	}

	/** A search does not wait for the project that is being indexed, if it is not in its scope. */
	public void testOtherProjectBeingIndexed() throws Exception {
		requestForOther(this.finishAll);
		assertTrue(this.otherStarted.await(60, TimeUnit.SECONDS));

		assertEquals(List.of("X.java"), search(IJavaSearchConstants.DECLARATIONS, scope("P"), null).get(60, TimeUnit.SECONDS));
	}

	/** The requests for a project in the scope are done before the ones that were waiting already. */
	public void testRequestsForScopeFirst() throws Exception {
		requestForOther(this.finishFirst);
		assertTrue(this.otherStarted.await(60, TimeUnit.SECONDS));
		requestForOther(this.finishAll);
		// the first reference in this project: the meta index does not know it yet
		addFileWithoutWaiting("/P/src/p/Y.java", "package p;\npublic class Y {\n	X field;\n}\n");

		assertEquals(List.of("Y.java"), search(IJavaSearchConstants.REFERENCES, scope("P"), this.finishFirst).get(60, TimeUnit.SECONDS));
		assertEquals("The other project should still be indexed", 1, this.finishAll.getCount());
	}

	/** The requests for a project in the scope are done in their order. */
	public void testOrderOfRequestsForScope() throws Exception {
		requestForOther(this.finishFirst);
		assertTrue(this.otherStarted.await(60, TimeUnit.SECONDS));
		List<Integer> done = new CopyOnWriteArrayList<>();
		for (int i = 0; i < 5; i++) {
			int number = i;
			request(new Path("/P"), () -> done.add(number));
			requestForOther(this.finishAll);
		}

		search(IJavaSearchConstants.DECLARATIONS, scope("P"), this.finishFirst).get(60, TimeUnit.SECONDS);
		assertEquals(List.of(0, 1, 2, 3, 4), done);
	}

	public void testWorkspaceScopeWaitsForAll() throws Exception {
		assertWaitsForOther(SearchEngine.createWorkspaceScope());
	}

	/** Searching in an empty scope is used to wait until everything is indexed. */
	public void testEmptyScopeWaitsForAll() throws Exception {
		assertWaitsForOther(SearchEngine.createJavaSearchScope(new IJavaElement[0]));
	}

	private void assertWaitsForOther(IJavaSearchScope scope) throws Exception {
		requestForOther(this.finishAll);
		assertTrue(this.otherStarted.await(60, TimeUnit.SECONDS));
		CompletableFuture<List<String>> search = search(IJavaSearchConstants.DECLARATIONS, scope, null);
		try {
			search.get(500, TimeUnit.MILLISECONDS);
			fail("The search should wait for the other project");
		} catch (TimeoutException e) {
			// expected
		}
		this.finishAll.countDown();
		search.get(60, TimeUnit.SECONDS);
	}

	private IJavaSearchScope scope(String project) {
		return SearchEngine.createJavaSearchScope(new IJavaElement[] { getJavaProject(project) }, IJavaSearchScope.SOURCES);
	}

	/**
	 * Searches for the type X in another thread.
	 *
	 * @param waiting counted down once the search waits for the index, or null
	 */
	private static CompletableFuture<List<String>> search(int limitTo, IJavaSearchScope scope, CountDownLatch waiting) {
		IProgressMonitor monitor = new NullProgressMonitor() {
			@Override
			public void subTask(String name) {
				if (waiting != null && name.contains(OTHER.toString())) {
					waiting.countDown();
				}
			}
		};
		return CompletableFuture.supplyAsync(() -> {
			List<String> files = new CopyOnWriteArrayList<>();
			SearchRequestor requestor = new SearchRequestor() {
				@Override
				public void acceptSearchMatch(SearchMatch match) {
					files.add(match.getResource().getName());
				}
			};
			SearchPattern pattern = SearchPattern.createPattern("p.X", IJavaSearchConstants.TYPE, limitTo, SearchPattern.R_EXACT_MATCH | SearchPattern.R_CASE_SENSITIVE);
			try {
				new SearchEngine().search(pattern, new SearchParticipant[] { SearchEngine.getDefaultSearchParticipant() }, scope, requestor, monitor);
			} catch (CoreException e) {
				throw new IllegalStateException(e);
			}
			return files;
		});
	}

	private void requestForOther(CountDownLatch finish) {
		request(OTHER, () -> {
			this.otherStarted.countDown();
			try {
				finish.await(120, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
	}

	private void request(IPath containerPath, Runnable body) {
		this.indexManager.request(new IndexRequest(containerPath, this.indexManager) {
			@Override
			public void ensureReadyToRun() {
				// does not change the index
			}
			@Override
			public boolean execute(IProgressMonitor progress) {
				body.run();
				return true;
			}
		});
	}

	private void addFileWithoutWaiting(String path, String contents) throws CoreException {
		IFile file = getFile(path);
		file.create(contents.getBytes(), IResource.FORCE, null);
	}
}
