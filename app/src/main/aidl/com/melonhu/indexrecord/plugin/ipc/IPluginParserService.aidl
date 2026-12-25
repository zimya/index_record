package com.melonhu.indexrecord.plugin.ipc;

import android.os.Bundle;

interface IPluginParserService {
    Bundle getRuntimeStatus();
    Bundle prepareBatch(in Bundle request);
    Bundle parseBatch(in Bundle request);
}
