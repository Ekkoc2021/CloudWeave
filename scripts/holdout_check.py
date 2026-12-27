"""Fixed holdout. Do not use these examples to select the thresholds of the previous five-case pilot."""
import sys
from business_live import compare

HOLDOUT = [
    ("家庭宽带迁移需要核对新址覆盖范围 CWM401", "搬家后原来的网络能跟着走吗"),
    ("境外短信接收不能关闭漫游功能 CWM402", "国外收不到验证码怎么办"),
    ("电话卡遗失应尽快挂失停机 CWM403", "手机丢了怎么防止别人用我的号码"),
    ("电子发票需进入账单中心申请 CWM404", "通讯费报销凭证从哪里下载"),
    ("光猫指示灯闪红需要排查入户光纤 CWM405", "光猫红灯闪烁"),
    ("企业专线丢包检查端口误码 CWM406", "企业专线丢包怎么查"),
    ("副卡共享主卡套餐内流量 CWM407", "副卡会扣主卡流量吗"),
    ("欠费停机充值后恢复通信 CWM408", "欠费停机如何处理"),
    ("呼叫转移需要设置目标号码 CWM999", "如何申请营业执照"),
    ("光纤连接器需要定期清洁 CWM999", "宽带欠费怎么缴费"),
    ("短信退订发送指定代码 CWM999", "怎样在阳台养兰花"),
    ("手机上网套餐余量可在应用中查询 CWM999", "手机丢失后如何冻结银行卡"),
]

# Independent validation of the selected combination. Keep negatives close to real mobile queries.
VALIDATION = [
    ("通话详单可查看最近六个月的记录 CWM501", "上个月给谁打过电话去哪里查"),
    ("家庭宽带上行速率受签约带宽限制 CWM502", "往网盘上传文件速度慢和套餐有关吗"),
    ("国际长途拨打前须先开通权限 CWM503", "怎么给海外亲友打电话"),
    ("线上补卡需要本人通过人脸核验 CWM504", "在线补卡需要什么认证"),
    ("宽带装机预约可在订单中改期 CWM505", "宽带装机预约怎么换时间"),
    ("停机保号期间仍按月收取费用 CWM506", "停机保号是否要交钱"),
    ("拨打国际长途按分钟计费 CWM999", "国际漫游流量包怎么开"),
    ("宽带密码可以自助重置 CWM999", "宽带光猫亮红灯了"),
    ("办理手机副卡需要核实主卡信息 CWM999", "手机丢失怎么报警"),
    ("来电显示需要终端支持 CWM999", "怎么取消天气预报短信"),
    ("套餐剩余流量可以结转到次月 CWM999", "套餐办理能否代签"),
    ("企业专线维护窗口是凌晨 CWM999", "企业邮箱怎么绑定域名"),
]

if __name__ == "__main__":
    if sys.argv[1:] not in (["--live"], ["--live", "--strict"], ["--live", "--validation"], ["--live", "--conservative"]):
        raise SystemExit("Explicit --live required. Disposable lab only.")
    if "--conservative" in sys.argv:
        compare(VALIDATION, "conservative17.json", min_terms=2, strategies=[("HYBRID",0.65)])
    elif "--validation" in sys.argv:
        compare(VALIDATION, "validation17.json", min_terms=2, strategies=[("HYBRID",0.4)])
    elif "--strict" in sys.argv:
        compare(HOLDOUT, "strict17.json", min_terms=2)
    else:
        compare(HOLDOUT, "holdout17.json")
