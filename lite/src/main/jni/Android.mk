LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE := studio_compute
LOCAL_SRC_FILES := ../../../../integration/ComputeProbe.c
LOCAL_CFLAGS := -DJava_app_concat_editor_HardwareActivity_npuProbe=Java_app_concat_editor_MainActivity_npuProbe
LOCAL_LDLIBS := -lneuralnetworks
LOCAL_LDFLAGS := -Wl,-z,max-page-size=16384
include $(BUILD_SHARED_LIBRARY)
