{
    line = $0
    sub(/^[[:space:]]+/, "", line)
    if (line == "" || line ~ /^[#!]/) next
    if (!match(line, /^[^=[:space:]:]+/)) next
    key = substr(line, RSTART, RLENGTH)
    if (key ~ /^spring\.r2dbc\./ || key ~ /^elasticsearch\./ ||
        key ~ /^arte\.observability\.sql-log\.(enabled|slow-threshold|trace-id|log-bind-values|bind-value-sql|bind-value-indexes)$/ ||
        key == "arte.article.search.elasticsearch.namespace" ||
        key == "arte.ai-search.index.read-alias" ||
        key == "arte.ai-search.index.write-alias" ||
        key == "arte.ai-search.index.generation-prefix" ||
        key == "arte.ai-search.sync.generation") print $0
}
