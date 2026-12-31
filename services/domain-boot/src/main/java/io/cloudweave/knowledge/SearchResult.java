package io.cloudweave.knowledge;

import java.util.List;

record SearchResult(RetrievalEngine.Page page, List<String> notices) {}
