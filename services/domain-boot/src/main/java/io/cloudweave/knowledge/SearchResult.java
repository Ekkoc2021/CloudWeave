package io.cloudweave.knowledge;

import java.util.List;

record SearchResult(List<KnowledgePort.Source> page, List<String> notices) {}
