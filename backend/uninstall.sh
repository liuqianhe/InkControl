#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/lib/common.sh"
# 如果射频是墨控关的，卸载时先还给系统；飞行模式或用户自己关的不动。
ic_radio_uninstall_restore
ic_prepare_restore
cs_request_restore
ic_log '模块卸载，恢复账本和用户备份保留'
