package com.example.linestampreplacer;

import android.os.Bundle;

interface IRemoteShellService {
    // Shizuku がユーザーサービスを破棄するときに呼ぶ特別なトランザクション
    void destroy() = 16777114;

    // シェル権限でコマンドを実行し、exit / out / err を返す
    Bundle exec(String command) = 1;
}
