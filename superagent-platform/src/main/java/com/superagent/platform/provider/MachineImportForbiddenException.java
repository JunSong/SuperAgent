package com.superagent.platform.provider;

import com.superagent.core.error.ForbiddenException;

/** The server's own keys belong to whoever runs the server: only its built-in company may import them. */
public class MachineImportForbiddenException extends ForbiddenException {

    public MachineImportForbiddenException() {
        super("只有平台自己的组织能导入本机的 Key；请直接填写你们公司自己的 Key");
    }
}
