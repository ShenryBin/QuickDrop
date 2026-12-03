package com.henry.quickdrop;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

/**
 * 下拉控制中心快捷磁贴：点一下立刻把电脑发来的文件拉进手机下载目录，不用切出当前 App。
 */
public final class PullTileService extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        Tile tile = getQsTile();
        if (tile != null) {
            tile.setState(DropReceiverService.isOnline() ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
            tile.updateTile();
        }
    }

    @Override
    public void onClick() {
        super.onClick();
        Toast.makeText(getApplicationContext(), "正在检查电脑发来的文件…", Toast.LENGTH_SHORT).show();
        DropReceiverService.triggerSyncNow(this);
    }
}
