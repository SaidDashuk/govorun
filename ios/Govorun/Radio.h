#include <stdint.h>
int gv_open_wifi(const char *address, int *joined);
int gv_send_wifi(int fd,const char *ip,const void *packet,int count);
int gv_read_wifi(int fd,char *ip,void *packet,int count);
void gv_opus_setup(void *encoder);
