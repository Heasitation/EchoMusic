// Build on Linux with the Oboe and JDK headers, -ffunction-sections -Wl,--gc-sections.
#include <cstring>
#include <cassert>
#include <thread>
#include "../../main/cpp/NativeAudio.cpp"

int main() {
    Queue q(8000,2);
    std::vector<int16_t> input(4000),output(4000);
    for (int i=0;i<4000;i++) input[i] = i;
    auto push = [&](int offset,int n) {
        return q.push(reinterpret_cast<uint8_t*>(input.data()+offset),n*2)/2;
    };
    assert(push(0,4000)==3200);
    assert(push(3200,800)==0);
    q.onAudioReady(nullptr,output.data(),900);
    assert(std::equal(output.begin(),output.begin()+1800,input.begin()));
    assert(push(3200,800)==800);
    q.volume.store(.5f);
    q.onAudioReady(nullptr,output.data(),1200);
    for(int i=0;i<2200;i++) assert(output[i]==(1800+i)/2);
    for(int i=2200;i<2400;i++) assert(output[i]==0);
    assert(q.read.load()==4000);
    q.volume.store(1.f);
    std::thread writer([&]() {
        for(int n=0;n<1000;n++) {
            int offset=0;
            while(offset<4000) offset+=push(offset,4000-offset);
        }
    });
    int received=0;
    while(received<4000000) {
        auto previous=q.read.load();
        q.onAudioReady(nullptr,output.data(),192);
        auto consumed=q.read.load()-previous;
        for(size_t i=0;i<consumed;i++) assert(output[i]==(received++)%4000);
        for(size_t i=consumed;i<384;i++) assert(output[i]==0);
    }
    writer.join();
    assert(q.onError(nullptr,Result::ErrorDisconnected) && q.failed.load());
}
