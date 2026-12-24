#!/usr/bin/env python3
"""Prints a google-services.json with made-up values, to check that the build takes a real one."""
import json

print(json.dumps({
    "project_info": {"project_number": "100000000000", "project_id": "made-up", "storage_bucket": "made-up.invalid"},
    "client": [{
        "client_info": {
            "mobilesdk_app_id": "1:100000000000:android:0000000000000000",
            "android_client_info": {"package_name": "com.tealamore.nudge"},
        },
        "oauth_client": [],
        "api_key": [{"current_key": "made-up"}],
        "services": {"appinvite_service": {"other_platform_oauth_client": []}},
    }],
    "configuration_version": "1",
}, indent=2))
