#include "Radio.h"
#include <arpa/inet.h>
#include <net/if.h>
#include <sys/socket.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>

#define GV_PORT 45733
#define GV_GROUP "239.255.71.83"
int gv_open_wifi(const char *address, int *joined) {
    unsigned int nic = if_nametoindex("en0");
    struct in_addr own;
    if (!nic || inet_pton(AF_INET,address,&own)!=1) return -1;
    int fd=socket(AF_INET,SOCK_DGRAM,0);
    if(fd<0)return -1;
    int yes=1;
    unsigned char ttl=1;
    setsockopt(fd,SOL_SOCKET,SO_REUSEADDR,&yes,sizeof(yes));
    struct sockaddr_in local={.sin_len=sizeof(local),.sin_family=AF_INET,.sin_port=htons(GV_PORT)};
    if(setsockopt(fd,IPPROTO_IP,IP_BOUND_IF,&nic,sizeof(nic)) ||
       bind(fd,(struct sockaddr*)&local,sizeof(local)) || fcntl(fd,F_SETFL,O_NONBLOCK)<0) {
        close(fd);return -1;
    }
    struct ip_mreq req={.imr_interface=own};
    inet_pton(AF_INET,GV_GROUP,&req.imr_multiaddr);
    *joined=setsockopt(fd,IPPROTO_IP,IP_MULTICAST_IF,&own,sizeof(own))==0 &&
        setsockopt(fd,IPPROTO_IP,IP_MULTICAST_TTL,&ttl,sizeof(ttl))==0 &&
        setsockopt(fd,IPPROTO_IP,IP_ADD_MEMBERSHIP,&req,sizeof(req))==0;
    return fd;
}
int gv_send_wifi(int fd,const char *ip,const void *packet,int count) {
    struct sockaddr_in to={.sin_len=sizeof(to),.sin_family=AF_INET,.sin_port=htons(GV_PORT)};
    if(inet_pton(AF_INET,ip,&to.sin_addr)!=1)return -1;
    return (int)sendto(fd,packet,count,0,(struct sockaddr*)&to,sizeof(to));
}
int gv_read_wifi(int fd,char *ip,void *packet,int count) {
    struct sockaddr_in from;
    socklen_t len=sizeof(from);
    int n=(int)recvfrom(fd,packet,count,0,(struct sockaddr*)&from,&len);
    if(n<=0 || !inet_ntop(AF_INET,&from.sin_addr,ip,INET_ADDRSTRLEN))return -1;
    return n;
}
// Swift cannot call the variadic encoder control API directly.
struct OpusEncoder;
extern int opus_encoder_ctl(struct OpusEncoder *,int,...);
void gv_opus_setup(void *encoder) {
    opus_encoder_ctl(encoder,4002,24000);
    opus_encoder_ctl(encoder,4010,4);
    opus_encoder_ctl(encoder,4012,1);
    opus_encoder_ctl(encoder,4014,8);
}
