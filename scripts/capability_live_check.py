"""Live chat + synthetic loopback MCP. Explicitly consumes model quota. Disposable lab only."""
from access_check import ADMIN, MEMBERS, TAG, finish, profile, request, rotate, save, scope, start
from capability_check import DISCOVER, INPUT, REG, SKILLS, fixture, proposal, review, skill, version
from resilience_check import app


def main():
    fixture("normal")
    used = {r["alias"] for r in request(REG)}
    source = next(r["remote"] for r in request(DISCOVER+"?limit=50")["items"]
                  if "desk_"+r["remote"] not in used)
    alias = "desk_"+source
    maker = MEMBERS+"/submit-"+TAG
    save(maker, profile(scope(), "ADMIN"))
    request(REG, proposal(source), token=rotate(maker))
    review(alias, "APPROVED")
    key = "live-"+TAG
    version(key, skill([alias], agents=[key], loading="ON_DEMAND", search=True,
                       summary="先加载规范，按工单号查询状态",
                       instructions="请按顺序调用 search_tools，query 必须为查询，然后使用返回的查询工具获取实时状态。"
                                    "完整保留返回的英文状态码，不要缩写，不要猜测。"))
    try:
        app("live", None, None, mode="AGENT", tools=[alias], requiredTools=[alias],
            inputNames=["workOrderId"], skillRef=key+"@1", timeoutSeconds=90,
            instructions="请先调用 load_skill 读取操作规范，严格执行步骤。必须用工具查出实际状态，再原样报告完整状态码。")
        holder = MEMBERS+"/read-"+TAG
        save(holder, profile(scope([key], objects=[alias+"/WO-21"])))
        employee = rotate(holder)
        result = finish(employee, start(employee, key, "请按操作规范查询 WO-21 的实时状态，回复完整状态码。", inputs=INPUT))
        assert "CW_PENDING_375" in result["answer"]
        assert fixture()["calls"] == 1
        print("PASS live chat: scoped employee, versioned Skill, search, approved MCP, one call and correct synthetic status")
    finally:
        request(SKILLS+"/"+key+"/retire", dict(expectedRevision=1), token=ADMIN)
        review(alias, "REVOKED")


if __name__ == "__main__":
    main()
