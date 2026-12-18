#include <jni.h>
#include <android/NeuralNetworks.h>
#include <stdint.h>
#include <stdio.h>
#include <math.h>
#include <time.h>
#include <string.h>
JNIEXPORT jstring JNICALL Java_app_concat_editor_HardwareActivity_npuProbe(JNIEnv* env,jobject self){
 char report[4096]=""; uint32_t count=0;
 int rc=ANeuralNetworks_getDeviceCount(&count);
 if(rc){snprintf(report,sizeof(report),"NNAPI enumeration error %d",rc);return (*env)->NewStringUTF(env,report);}
 for(uint32_t i=0;i<count;i++){
 ANeuralNetworksDevice* d=NULL; const char* name="unknown"; int32_t type=0;
 if(ANeuralNetworks_getDevice(i,&d))continue;
 ANeuralNetworksDevice_getName(d,&name); ANeuralNetworksDevice_getType(d,&type);
 size_t pos=strlen(report); if(pos>3500)break;
 snprintf(report+pos,sizeof(report)-pos,"%s type=%d ",name,type);
 if(type!=ANEURALNETWORKS_DEVICE_ACCELERATOR){strcat(report,"skipped (not accelerator)\n");continue;}
 ANeuralNetworksModel* m=NULL; ANeuralNetworksCompilation* c=NULL; ANeuralNetworksExecution* e=NULL;
 uint32_t dims[]={4}, ins[]={0,1,2}, outs[]={3}, inputs[]={0,1};
 ANeuralNetworksOperandType tensor={ANEURALNETWORKS_TENSOR_FLOAT32,1,dims,0,0}, scalar={ANEURALNETWORKS_INT32,0,NULL,0,0};
 int32_t activation=0; float a[]={1,2,3,4},b[]={5,6,7,8},o[4]={0}; bool supported=false;
 struct timespec start,end; double ms=0;
 #define TRY(x) do{rc=(x);if(rc)goto cleanup;}while(0)
 TRY(ANeuralNetworksModel_create(&m));
 TRY(ANeuralNetworksModel_addOperand(m,&tensor));TRY(ANeuralNetworksModel_addOperand(m,&tensor));TRY(ANeuralNetworksModel_addOperand(m,&scalar));TRY(ANeuralNetworksModel_addOperand(m,&tensor));
 TRY(ANeuralNetworksModel_setOperandValue(m,2,&activation,sizeof(activation)));
 TRY(ANeuralNetworksModel_addOperation(m,ANEURALNETWORKS_ADD,3,ins,1,outs));
 TRY(ANeuralNetworksModel_identifyInputsAndOutputs(m,2,inputs,1,outs));TRY(ANeuralNetworksModel_finish(m));
 const ANeuralNetworksDevice* devices[]={d};
 TRY(ANeuralNetworksModel_getSupportedOperationsForDevices(m,devices,1,&supported));
 if(!supported){rc=-100;goto cleanup;}
 TRY(ANeuralNetworksCompilation_createForDevices(m,devices,1,&c));TRY(ANeuralNetworksCompilation_finish(c));
 TRY(ANeuralNetworksExecution_create(c,&e));TRY(ANeuralNetworksExecution_setInput(e,0,NULL,a,sizeof(a)));TRY(ANeuralNetworksExecution_setInput(e,1,NULL,b,sizeof(b)));TRY(ANeuralNetworksExecution_setOutput(e,0,NULL,o,sizeof(o)));
 clock_gettime(CLOCK_MONOTONIC,&start);TRY(ANeuralNetworksExecution_compute(e));clock_gettime(CLOCK_MONOTONIC,&end);
 ms=(end.tv_sec-start.tv_sec)*1000.0+(end.tv_nsec-start.tv_nsec)/1e6;
 for(int j=0;j<4;j++)if(fabsf(o[j]-(6+2*j))>0.001f || !isfinite(o[j]))rc=-101;
 cleanup:
 if(e)ANeuralNetworksExecution_free(e);if(c)ANeuralNetworksCompilation_free(c);if(m)ANeuralNetworksModel_free(m);
 pos=strlen(report);snprintf(report+pos,sizeof(report)-pos,"ADD %s rc=%d output=[%.1f,%.1f,%.1f,%.1f] %.3f ms\n",rc?"FAIL":"PASS",rc,o[0],o[1],o[2],o[3],ms);
 }
 if(!count)strcpy(report,"No NNAPI devices");
 return (*env)->NewStringUTF(env,report);
}
